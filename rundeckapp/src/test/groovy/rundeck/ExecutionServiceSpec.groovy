package rundeck

import org.grails.async.factory.SynchronousPromiseFactory
import grails.async.Promises
import com.dtolabs.rundeck.core.execution.ExecutionTypes
import grails.web.mapping.LinkGenerator
import com.dtolabs.rundeck.core.common.IFramework
import org.rundeck.app.AppConstants
import com.dtolabs.rundeck.core.config.Features
import com.dtolabs.rundeck.core.logging.LogEventControl
import com.dtolabs.rundeck.core.logging.LogLevel
import com.dtolabs.rundeck.core.logging.PluginLoggingContext
import com.dtolabs.rundeck.core.logging.internal.LogFlusher
import com.dtolabs.rundeck.server.plugins.logging.KeyValueDataLogFilterPlugin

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


import com.dtolabs.rundeck.app.support.ExecutionQuery
import com.dtolabs.rundeck.app.support.QueueQuery
import com.dtolabs.rundeck.core.authorization.AuthContext
import com.dtolabs.rundeck.core.authorization.SubjectAuthContext
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.dispatcher.ExecutionState
import com.dtolabs.rundeck.core.execution.workflow.DataOutput
import com.dtolabs.rundeck.core.execution.workflow.NodeFirstWorkflowExecutor
import com.dtolabs.rundeck.core.execution.workflow.NodeRecorder
import com.dtolabs.rundeck.core.execution.workflow.WFSharedContext
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepResult
import com.dtolabs.rundeck.core.plugins.PluginConfigSet
import com.dtolabs.rundeck.core.plugins.PluginRegistry
import com.dtolabs.rundeck.core.plugins.PluggableProviderService
import com.dtolabs.rundeck.core.plugins.SimplePluginProviderLoader
import com.dtolabs.rundeck.plugins.ServiceNameConstants
import com.dtolabs.rundeck.core.utils.ThreadBoundOutputStream
import com.dtolabs.rundeck.execution.WorkflowExecutionListenerTest
import groovy.time.TimeCategory
import org.rundeck.app.auth.types.AuthorizingProject
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.app.components.jobs.JobQuery
import org.rundeck.app.authorization.domain.execution.AuthorizingExecution
import rundeck.data.constants.ExecutionConstants
import rundeck.data.report.SaveReportRequestImpl
import org.rundeck.app.data.providers.GormExecReportDataProvider
import org.rundeck.app.data.providers.GormReferencedExecutionDataProvider
import org.rundeck.app.data.providers.GormJobStatsDataProvider
import org.rundeck.app.data.model.v1.execution.dto.StatsContent
import org.rundeck.app.data.providers.GormUserDataProvider
import org.rundeck.core.auth.AuthConstants
import com.dtolabs.rundeck.core.common.Framework
import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.NodeFilter
import com.dtolabs.rundeck.core.common.NodeSetImpl
import com.dtolabs.rundeck.core.common.SelectorUtils
import com.dtolabs.rundeck.core.data.SharedDataContextUtils
import com.dtolabs.rundeck.core.dispatcher.ContextView
import com.dtolabs.rundeck.core.dispatcher.DataContextUtils
import com.dtolabs.rundeck.core.execution.ExecutionContextImpl
import com.dtolabs.rundeck.core.execution.ExecutionListener
import com.dtolabs.rundeck.core.execution.dispatch.DispatcherResult
import com.dtolabs.rundeck.core.execution.component.ContextComponent
import com.dtolabs.rundeck.core.execution.workflow.StepExecutionContext
import com.dtolabs.rundeck.core.execution.workflow.WorkflowItemErrorHandlerContext
import com.dtolabs.rundeck.core.execution.workflow.WorkflowExecutionResult
import com.dtolabs.rundeck.core.execution.workflow.StepNodeUsageStore
import com.dtolabs.rundeck.core.execution.StatusResult
import com.dtolabs.rundeck.core.execution.StepExecutionItem
import com.dtolabs.rundeck.core.execution.workflow.steps.StepExecutor
import rundeck.services.events.ExecutionCompleteEvent
import com.dtolabs.rundeck.core.execution.workflow.steps.FailureReason
import com.dtolabs.rundeck.core.execution.workflow.steps.StepException
import com.dtolabs.rundeck.core.execution.workflow.steps.StepExecutionResultImpl
import com.dtolabs.rundeck.core.execution.workflow.steps.StepFailureReason
import com.dtolabs.rundeck.core.execution.workflow.WorkflowExecutionService
import com.dtolabs.rundeck.core.jobs.JobLifecycleStatus
import com.dtolabs.rundeck.core.jobs.ExecutionLifecycleStatus
import com.dtolabs.rundeck.core.jobs.ExecutionLifecycleComponentHandler
import com.dtolabs.rundeck.core.jobs.SubWorkflowExecutionItem
import com.dtolabs.rundeck.core.execution.workflow.WorkflowExecutionItem
import com.dtolabs.rundeck.core.execution.workflow.WorkflowExecutionListener
import com.dtolabs.rundeck.core.execution.workflow.StepNodeUsageWorkflowListener
import com.dtolabs.rundeck.core.execution.workflow.IWorkflow
import com.dtolabs.rundeck.core.storage.keys.KeyStorageTree
import com.dtolabs.rundeck.execution.ExecutionItemFactory
import com.dtolabs.rundeck.core.jobs.JobRefCommand
import grails.testing.gorm.DataTest
import grails.testing.services.ServiceUnitTest
import grails.testing.spring.AutowiredTest
import org.grails.events.bus.SynchronousEventBus
import org.grails.plugins.metricsweb.MetricService
import org.grails.web.json.JSONObject
import org.rundeck.app.services.ExecutionFile
import org.rundeck.core.auth.access.UnauthorizedAccess
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.storage.api.PathUtil
import org.rundeck.storage.api.StorageException
import org.springframework.context.MessageSource
import rundeck.data.util.OptionsParserUtil
import rundeck.services.*
import rundeck.services.data.UserDataService
import com.dtolabs.rundeck.core.config.FeatureService
import rundeck.services.logging.ExecutionLogWriter
import rundeck.services.logging.WorkflowStateFileLoader
import spock.lang.Specification
import spock.lang.Unroll

import com.dtolabs.rundeck.core.audit.AuditEvent
import com.dtolabs.rundeck.plugins.audit.AuditEventListener
import rundeck.services.audit.AuditEventsService
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Timestamp
import javax.sql.DataSource
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Created by greg on 2/17/15.
 */
class ExecutionServiceSpec extends Specification implements ServiceUnitTest<ExecutionService>, DataTest, AutowiredTest {

    Class[] getDomainClassesToMock() {
        [Execution, User, ScheduledExecution, Workflow, CommandExec, Option, ExecReport, LogFileStorageRequest, ReferencedExecution, ScheduledExecutionStats, Notification]
    }

    def setup(){
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService)
        service.executionValidatorService = new ExecutionValidatorService()
        service.logFileStorageService=Mock(LogFileStorageService)
        service.fileUploadService=Mock(FileUploadService)

        mockDataService(UserDataService)
        GormUserDataProvider provider = new GormUserDataProvider()
        GormExecReportDataProvider providerExec = new GormExecReportDataProvider()
        GormReferencedExecutionDataProvider referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        service.userDataProvider = provider
        service.execReportDataProvider = providerExec
        service.referencedExecutionDataProvider = referencedExecutionDataProvider
        service.jobStatsDataProvider = new GormJobStatsDataProvider()
        provider.featureService = Mock(FeatureService){
            featurePresent(Features.CASE_INSENSITIVE_USERNAME) >> false
        }
        service.reportService = Mock(ReportService)
    }

    private Map createJobParams(Map overrides = [:]) {
        [
                jobName       : 'blue',
                project       : 'AProject',
                groupPath     : 'some/where',
                description   : 'a job',
                argString     : '-a b -c d',
                workflow      : new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ),
                serverNodeUUID: null,
                scheduled     : true
        ] + overrides
    }
    @Unroll
    def "expand date strings"() {
        given:
        // Fix JVM timezone to UTC so expected values are portable across test environments
        def originalTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        def cal = new GregorianCalendar(1970, 0, 14, 8, 20, 30)
        Date thedate = cal.time

        when:
        def result = service.expandDateStrings(input, thedate)

        then:
        result == expected

        cleanup:
        TimeZone.setDefault(originalTz)

        where:
        input                                          | expected
        ''                                             | ''

        '${DATE:yyyy-MM-dd}'                           | '1970-01-14'
        '${DATE:yyyy-MM-dd} blah ${DATE:yyyy-MM-dd}'   | '1970-01-14 blah 1970-01-14'
        '${DATE:yyyy-MM-dd} blah ${DATE+3:yyyy-MM-dd}' | '1970-01-14 blah 1970-01-17'
        '${DATE-7:yyyy-MM-dd}'                         | '1970-01-07'
        'invalid ${DATE-asdf7:yyyy-MM-dd}'             | 'invalid ${DATE-asdf7:yyyy-MM-dd}'
        '${DATE:HH:mm:ss}'                             | '08:20:30'
        '${DATE:yyyy-MM-dd HH:mm:ss}'                  | '1970-01-14 08:20:30'
        // TZ-aware: Asia/Tokyo is UTC+9, so 08:20:30 UTC = 17:20:30 JST
        '${DATE:HH:mm:ss:Asia/Tokyo}'                  | '17:20:30'
        // 1970-01-15 08:20:30 UTC = 1970-01-15 03:20:30 EST (UTC-5 in January)
        '${DATE+1:HH:mm:ss:America/New_York}'          | '03:20:30'
        // Unknown TZ segment — falls back to treating full string as FORMAT; SimpleDateFormat rejects it, token left unexpanded
        '${DATE:HH:mm:ss:NotAZone}'                    | '${DATE:HH:mm:ss:NotAZone}'
    }
    void "retry execution otherwise running"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                uuid: UUID.randomUUID().toString(),
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        def exec = new Execution(
                scheduledExecution: job,
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'userB',
                project: 'AProject'
        ).save()
        def exec2 = new Execution(
                scheduledExecution: job,
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'user',
                project: 'AProject'
        ).save()
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        when:
        Execution e2 = service.createExecution(job, authContext, null, ['extra.option.test': '12'], true, exec2.id)

        then:
        ExecutionServiceException e = thrown()
        e.code == 'conflict'
        e.message ==~ /.*running executions has been reached.*/
    }

    void "retry execution new execution"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        def exec = new Execution(
                scheduledExecution: job,
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'user',
                project: 'AProject',
                executionType: 'scheduled'
        ).save()
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(job, authContext, null, ['extra.option.test': '12',executionType: 'scheduled'], true, exec.id)

        then:
        e2 != null
        e2.executionType == 'scheduled'
    }

    void "create execution as user"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['extra.option.test': '12', executionType: 'user']
        )

        then:
        e2 != null
        e2.user == 'testuser'
    }

    @Unroll
    void "create execution publishes audit RUN event with username from execution record"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'auditJob',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'audit test job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo test'])]
                ),
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getNodes(_, _) >> null
        }

        AuditEvent capturedEvent = null
        CountDownLatch latch = new CountDownLatch(1)

        def auditSvc = new AuditEventsService()
        auditSvc.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> 'test-uuid'
            getServerHostname() >> 'test-host'
        }
        auditSvc.installedPlugins = [:]
        auditSvc.addListener(new AuditEventListener() {
            @Override
            void onEvent(AuditEvent event) {
                capturedEvent = event
                latch.countDown()
            }
        })
        service.auditEventsService = auditSvc

        when: "execution is created — security context has no real user (simulates scheduled/API/webhook contexts)"
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> contextUser
        }
        Execution e2 = service.createExecution(
                job,
                authContext,
                runAsUser,
                [executionType: execType]
        )
        latch.await(3, TimeUnit.SECONDS)

        then: "audit event username is taken from execution.user, not from the security context"
        e2 != null
        e2.user == expectedUser
        capturedEvent != null
        capturedEvent.userInfo.username == expectedUser

        where:
        execType    | contextUser   | runAsUser      | expectedUser
        'scheduled' | 'job-creator' | null           | 'job-creator'   // Quartz thread: job creator
        'user'      | 'john.doe'    | null           | 'john.doe'      // interactive: auth user
        'user'      | 'john.doe'    | 'run-as-user'  | 'run-as-user'   // run-as: override user
    }

    void "create execution expand date strings"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: argString,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                null,
                [executionType: 'user']
        )

        then:
        e2 != null
        e2.argString =~ resultPat

        where:
        argString                                             | resultPat
        '-opt1 blah -opt2 ${DATE:yyyy-MM-dd}'                 | /-opt1 blah -opt2 \d{4}-\d{2}-\d{2}/
        '-opt1 ${DATE+1:yyyy-MM-dd} -opt2 ${DATE:yyyy-MM-dd}' | /-opt1 \d{4}-\d{2}-\d{2} -opt2 \d{4}-\d{2}-\d{2}/
    }

    void "create execution and prep expand date strings"() {

        given:
        ScheduledExecution scheduledExecution = new ScheduledExecution(
                jobName: 'Temp/adHoc',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a Adhoc command job',
                argString: argString,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )

        def params = [
                project    : 'AProject',
                groupPath  : 'some/where',
                description: 'a job',
                argString  : argString,
                user       : 'bob',
                workflow   : scheduledExecution.workflow,
                retry      : '1'
        ]

        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }

        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }

        when:
        Execution e2 = service.createExecutionAndPrep(
                scheduledExecution,
                authContext,
                params
        )

        then:
        e2 != null
        e2.argString =~ resultPat

        where:
        argString                                             | resultPat
        '-opt1 blah -opt2 ${DATE:yyyy-MM-dd}'                 | /-opt1 blah -opt2 \d{4}-\d{2}-\d{2}/
        '-opt1 ${DATE+1:yyyy-MM-dd} -opt2 ${DATE:yyyy-MM-dd}' | /-opt1 \d{4}-\d{2}-\d{2} -opt2 \d{4}-\d{2}-\d{2}/
    }
    void "execute job as user"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                user: 'test1',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            authorizeProjectJobAll(*_) >> true
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            isProjectExecutionEnabled(_) >> true
        }
        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> true
        }

        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        when:
        def result = service.executeJob(job, authContext, 'test2', [executionType: 'user'])

        then:
        1 * service.scheduledExecutionService.scheduleTempJob(job, 'test2', authContext, _, [:], [:], 0) >> { args ->
            args[3].id
        }
        result != null
        result.success
        result.executionId != null
        result.name == job.jobName
        result.execution != null
        result.executionId == result.execution.id
        result.execution.user == 'test2'

    }

    void "execute ad-hoc scheduled job as user"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'purple',
                project: 'AProject',
                user: 'test1',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        def Map params  = [runAtTime: "2080-01-01T12:10:01.000+0000"]
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
            }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)

        Calendar expectCal = Calendar.getInstance()
        expectCal.set(year: 2080, month: Calendar.JANUARY, dayOfMonth: 1, hourOfDay: 12, minute: 10, second: 1)
        Date expected = expectCal.getTime()

        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> true
        }

        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }


        when:
        def result = service.scheduleAdHocJob(job, authContext, 'test2', params)

        then:
        1 * service.scheduledExecutionService.scheduleAdHocJob(*_) >> { args ->
            final Date startDate    = args[6]
            // The start time may differ slightly (milliseconds)
            assert startDate.getTime() - expected.getTime() <= 500 ||
                startDate.getTime() - expected.getTime() >= -500
            return expected
        }
        result != null
        result.success
        result.executionId != null
        result.name == job.jobName
        result.execution != null
        result.executionId == result.execution.id
        result.execution.user == 'test2'
        result.nextRun.getTime() == expected.getTime()
    }

    @Unroll
    def "log execution state"(
            String statusString,
            String resultStatus,
            boolean issuccess,
            boolean iscancelled,
            boolean istimedout,
            boolean willretry,
            String succeededList,
            String failedList,
            String filter
    ) {
        given:
        def params = [:]
        service.reportService = Stub(ReportService) {
            reportExecutionResult(_) >> { args ->
                SaveReportRequestImpl saveReportRequest = args[0]
                params = [
                        'executionId': saveReportRequest.executionId,
                        'jcJobId': saveReportRequest.jobId,
                        'reportId': saveReportRequest.reportId,
                        'adhocExecution': saveReportRequest.adhocExecution,
                        'ctxProject': saveReportRequest.project,
                        'author': saveReportRequest.author,
                        'title': saveReportRequest.title,
                        'status': saveReportRequest.status,
                        'node': saveReportRequest.node,
                        'message': saveReportRequest.message,
                        'dateStarted': saveReportRequest.dateStarted,
                        'dateCompleted': saveReportRequest.dateCompleted,
                        'succeededNodeList': saveReportRequest.succeededNodeList,
                        'failedNodeList': saveReportRequest.failedNodeList,
                        'filterApplied': saveReportRequest.filterApplied,
                ]
            }
        }
        when:
        service.logExecution(
                null,
                'test1',
                'user1',
                issuccess,
                statusString,
                11,
                new Date(),
                'abc',
                'job1',
                'blah',
                iscancelled,
                istimedout,
                willretry,
                '1/1/1',
                null,
                succeededList,
                failedList,
                filter
        )

        then:
        params.executionId == 11
        params.jcJobId == 'abc'
        params.reportId == 'job1'
        params.adhocExecution == false
        params.ctxProject == 'test1'
        params.author == 'user1'
        params.title == 'blah'
        params.status == resultStatus
        params.node == '1/1/1'
        params.message == "Job status ${statusString}"
        params.dateStarted != null
        params.dateCompleted != null
        params.succeededNodeList == succeededList
        params.failedNodeList == failedList
        params.filterApplied == filter

        where:
        statusString        | resultStatus | issuccess | iscancelled | istimedout | willretry | succeededList | failedList | filter
        'succeeded'         | 'succeed'    | true      | false       | false      | false     | 'nodea'       | null       | 'tags: linux'
        'true'              | 'succeed'    | true      | false       | false      | false     | 'nodea'       | 'nodeb'    | 'tags: linux'
        'custom'            | 'other'      | false     | false       | false      | false     | 'nodea'       | 'nodeb'    | '.*'
        'other status'      | 'other'      | false     | false       | false      | false     | null          | null       | null
        'false'             | 'fail'       | false     | false       | false      | false     | null          | null       | null
        'failed'            | 'fail'       | false     | false       | false      | false     | null          | null       | null
        'aborted'           | 'cancel'     | false     | true        | false      | false     | null          | null       | null
        'timedout'          | 'timeout'    | false     | false       | true       | false     | null          | null       | null
        'failed-with-retry' | 'retry'      | false     | false       | false      | true      | null          | null       | null
    }

    def "createJobReferenceContext secure opts blank values"() {
        given:
        def context = ExecutionContextImpl.builder()
                .
                threadCount(1)
                .
                keepgoing(false)
                .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                .
                privateDataContext(['option': [:],])
                .
                user('aUser')
                .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        def opt1 = new Option(name: 'test1', enforced: false, required: false, secureInput: true)
        def opt2 = new Option(name: 'test2', enforced: false, required: false, secureInput: true, secureExposed: true)
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        null != se.save()

        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * filterAuthorizedNodes(*_)
        }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                ['-test1', '${option.test1}', '-test2', '${option.test2}'] as String[],
                null, null, null, null, null, null, false, false, true, false
        )

        then:
        newCtxt.dataContext['secureOption'] == ['test2': '']
        newCtxt.dataContext['option'] == ['test2': '']
        newCtxt.privateDataContext['option'] == ['test1': '']
    }

    def "createJobReferenceContext writes an unreadable secure option default to the job log"() {
        given:
        def listener = Mock(com.dtolabs.rundeck.core.execution.ExecutionListener)
        def context = ExecutionContextImpl.builder()
                .threadCount(1)
                .keepgoing(false)
                .dataContext(['option': [:], 'secureOption': [:], 'job': ['execid': '123']])
                .privateDataContext(['option': [:]])
                .user('aUser')
                .executionListener(listener)
                .build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ),
        )
        se.addToOptions(new Option(
                name: 'test1', enforced: false, required: false, secureInput: true, defaultStoragePath: 'keys/test1'
        ))
        null != se.save()

        def tree = Mock(KeyStorageTree)
        tree.hasPassword('keys/test1') >> { throw new NullPointerException('plugin boom') }
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.frameworkService = Mock(FrameworkService) {
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
        }
        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> tree
        }
        service.jobStateService = Mock(JobStateService)

        when:
        service.createJobReferenceContext(se, null, context, [] as String[], null, null, null, null, null, null, false, false, false, false)

        then: "the job continues, and the failure is written to the job log as a warning"
        noExceptionThrown()
        1 * listener.log(com.dtolabs.rundeck.core.Constants.WARN_LEVEL, { String m ->
            m.contains("Option 'test1'") && m.contains('keys/test1') && m.contains('plugin boom')
        })
    }

    def "createJobReferenceContext global vars"() {
        given:
        def context = ExecutionContextImpl.builder()
                .
                threadCount(1)
                .
                keepgoing(false)
                .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                .
                privateDataContext(['option': [:],])
                .
                user('aUser')
                .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        null != se.save()

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_) >> ['a': 'b', c: 'd']
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                [] as String[],null,false,null,null,false,null,false,false,true, false
        )

        then:
        newCtxt.dataContext['globals'] == [a: 'b', c: 'd']
    }

    def "createJobReferenceContext expands DATE template strings"() {
        given:
        def context = ExecutionContextImpl.builder().with {
            threadCount 1
            keepgoing false
            dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
            privateDataContext(['option': [:],])
            user 'aUser'
            build()
        }
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                options: [
                        new Option(name: 'blah', enforced: false, required: false),
                        new Option(name: 'blah2', enforced: false, required: false),
                ],
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                )
        null != se.save()
        Execution exec = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false,
                scheduledExecution: se,
                dateStarted: new Date(2015 - 1900, 02, 03, 04, 05, 06)
        )
        null != exec.save()


            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                exec,
                context,
                args as String[],
                null, null, null, null, null, null, false, false, true, false
        )

        then:
        newCtxt.dataContext['option'] == result

        where:
        args                                       | result
        ['-blah', 'xyz', '-blah2', '${DATE:yyyy}'] | ['blah': 'xyz', blah2: '2015']
    }

    def "createJobReferenceContext secure opts default storage path values should be read from storage"() {
        given:
        def context = ExecutionContextImpl.builder()
                .
                threadCount(1)
                .
                keepgoing(false)
                .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                .
                privateDataContext(['option': [:],])
                .
                user('aUser')
                .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        def opt1 = new Option(
                name: 'test1',
                enforced: false,
                required: false,
                secureInput: true,
                defaultStoragePath: 'keys/test1'
        )
        def opt2 = new Option(
                name: 'test2',
                enforced: false,
                required: false,
                secureInput: true,
                secureExposed: true,
                defaultStoragePath: 'keys/test2'
        )
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        null != se.save()

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.storageService = Mock(StorageService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                [] as String[],//null values for the input options
                null, null, null, null, null, null, false, false, true, false
        )

        then:
        newCtxt.dataContext['secureOption'] == ['test2': 'newtest2']
        newCtxt.dataContext['option'] == ['test2': 'newtest2']
        newCtxt.privateDataContext['option'] == ['test1': 'newtest1']

        service.storageService.storageTreeWithContext(_) >> Mock(KeyStorageTree) {
            1 * hasPassword('keys/test1') >> true
            1 * readPassword('keys/test1') >> {
                return 'newtest1'.bytes
            }
            1 * hasPassword('keys/test2') >> true
            1 * readPassword('keys/test2') >> {
                return 'newtest2'.bytes
            }
        }
    }

    def "createJobReferenceContext secure opts replacement values"() {
        given:
        def context = ExecutionContextImpl.builder()
                .
                threadCount(1)
                .
                keepgoing(false)
                .
                dataContext(
                        ['option': ['monkey': 'wakeful'], 'secureOption': ['test2': 'zimbo'], 'job': ['execid': '123']]
                )
                .
                privateDataContext(['option': ['zilch': 'phoenix'],])
                .
                user('aUser')
                .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        def opt1 = new Option(name: 'test1', enforced: false, required: false, secureInput: true)
        def opt2 = new Option(name: 'test2', enforced: false, required: false, secureInput: true, secureExposed: true)
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        null != se.save()

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                ['-test1', '${option.zilch}', '-test2', '${option.test2}'] as String[],
                null, null, null, null, null, null, false, false, true, false
        )

        then:

        newCtxt.dataContext['secureOption'] == ['test2': 'zimbo']
        newCtxt.dataContext['option'] == ['test2': 'zimbo']
        newCtxt.privateDataContext['option'] == ['test1': 'phoenix']
    }

    @Unroll
    def "createJobReferenceContext shared variable expansion in args with node? #nodename"() {
        given:
        def sharedContext = SharedDataContextUtils.sharedContext()
        sharedContext.merge(ContextView.global(), DataContextUtils.context("rarity", [globular: "globalvalue"]))
        sharedContext.merge(ContextView.node('anode'), DataContextUtils.context("rarity", [globular: "anodevalue"]))
        def context = ExecutionContextImpl
                .builder()
                .threadCount(1)
                .keepgoing(false)

                .dataContext(
                ['option': ['monkey': 'wakeful'], 'secureOption': ['test2': 'zimbo'], 'job': ['execid': '123']]
        )
                .privateDataContext(['option': ['zilch': 'phoenix'],])
                .mergeSharedContext(sharedContext)
                .user('aUser')
                .build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                )
        null != se
        def opt1 = new Option(name: 'test1', enforced: false, required: false, secureInput: true)
        def opt2 = new Option(name: 'test2', enforced: false, required: false, secureInput: true, secureExposed: true)
        def opt3 = new Option(name: 'test3', enforced: false, required: false, secureInput: false)
        assert opt1.validate()
        assert opt2.validate()
        assert opt3.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        se.addToOptions(opt3)
        null != se.save()

        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * filterAuthorizedNodes(*_)
        }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        def contextNode = nodename ? new NodeEntryImpl(nodename) : null

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                ['-test3', '${rarity.globular}', '-test1', '${option.zilch}', '-test2', '${option.test2}'] as String[],
                null, null, null, null, null,
                contextNode,
                false, false, true, false
        )

        then:
        sharedContext.resolve(ContextView.global(), 'rarity', 'globular') == 'globalvalue'
        newCtxt.dataContext['secureOption'] == ['test2': 'zimbo']
        newCtxt.dataContext['option'] == ['test2': 'zimbo', 'test3': expect]
        newCtxt.privateDataContext['option'] == ['test1': 'phoenix']

        where:
        nodename | expect
        null     | 'globalvalue'
        'anode'  | 'anodevalue'
        'bnode'  | 'globalvalue'
    }

    @Unroll
    def "overrideJobReferenceNodeFilter uses shared variable expansion in #nodeFilter"() {
        given:
        def sharedContext = SharedDataContextUtils.sharedContext()
        sharedContext.merge(ContextView.global(), DataContextUtils.context("shared", [nodea: "b"]))
        sharedContext.merge(ContextView.global(), DataContextUtils.context("global", [nodea: "a"]))
        sharedContext.merge(ContextView.node('anode'), DataContextUtils.context("shared", [nodea: "c"]))
        sharedContext.merge(ContextView.node('anode'), DataContextUtils.context("nodecontext", [nodea: "a"]))

        def makeNodeSet = { list ->
            def nodeset = new NodeSetImpl()
            list.each {
                nodeset.putNode(new NodeEntryImpl(it))
            }
            nodeset
        }
        def allNodes = makeNodeSet(['a', 'b', 'c', 'x', 'y', 'z'])
        def context = ExecutionContextImpl.builder()
                                          .nodes(allNodes)
                                          .nodeSelector(SelectorUtils.nodeList(['a', 'b', 'c', 'x', 'y', 'z']))
                                          .threadCount(1)
                                          .keepgoing(false)
                                          .dataContext(DataContextUtils.context('data', [nodea: 'z']))
                                          .mergeSharedContext(sharedContext)
                                          .build()

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    args[2]
                }
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(_, _) >> { args ->
                com.dtolabs.rundeck.core.common.NodeFilter.filterNodes(args[0], allNodes)
            }
            0 * _(*_)
        }

        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)


        when:

        def newCtxt = service.overrideJobReferenceNodeFilter(
                null,
                context,
                ExecutionContextImpl.builder().build(),
                nodeFilter,
                2,
                true,
                null,
                null,
                false
        )

        then:
        newCtxt.nodes.nodeNames == expect as Set

        where:
        nodeFilter                       | expect
        'x y'                            | ['x', 'y']
        '${bad.wrong} x y'               | ['x', 'y']
        '${data.nodea} x y'              | ['z', 'x', 'y']
        '${global.nodea} x y'            | ['a', 'x', 'y']
        '${shared.nodea} x y'            | ['b', 'x', 'y']
        '${shared.nodea@anode} x y'      | ['c', 'x', 'y']
        '${nodecontext.nodea} x y'       | ['x', 'y']
        '${nodecontext.nodea@anode} x y' | ['a', 'x', 'y']
    }

    /**
     * Build a node set from node name to instanceid attribute.
     */
    private static NodeSetImpl nodeSetOf(Map<String, String> nameToInstanceId) {
        def nodeset = new NodeSetImpl()
        nameToInstanceId.each { name, id ->
            def n = new NodeEntryImpl(name)
            n.setAttribute('instanceid', id)
            nodeset.putNode(n)
        }
        nodeset
    }

    /**
     * End to end through createJobReferenceContext: with useChildNodes and a referenced job in a different project,
     * the referenced job's project (not the parent's) is used for node selection and authorization. Without
     * useChildNodes, or when the referenced job is in the parent's project, behavior is unchanged.
     */
    @Unroll
    def "createJobReferenceContext useChildNodes=#useChild outer=#outerProject jobProject=#jobProject jobFilter=#jobFilter override=#filter uses #project nodes, intersect=#intersect"() {
        given:
        def parentNodes = nodeSetOf(['vm-web-01': 'i-0abc', 'vm-web-02': 'i-0def'])
        def childNodes = nodeSetOf(['web-01.example.com': 'i-0abc', 'web-02.example.com': 'i-0def'])
        def context = ExecutionContextImpl.builder()
                                          .frameworkProject(outerProject)
                                          .framework(Mock(Framework) { getFrameworkNodeName() >> 'rundeck-cluster-node1' }) // getFramework() only exposes a concrete Framework
                                          .nodes(nodeSetOf(['vm-web-01': 'i-0abc'])) // parent step's current nodes
                                          .threadCount(1)
                                          .keepgoing(false)
                                          .dataContext(['option': [:], 'secureOption': [:], 'job': ['execid': '123', 'project': 'projB']]) // parent job is in projB
                                          .privateDataContext(['option': [:]])
                                          .user('aUser')
                                          .build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'child',
                project: jobProject,
                groupPath: 'some/where',
                description: 'a job',
                doNodedispatch: jobFilter != null,
                filter: jobFilter,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ),
        )
        assert se.save()

        def authProjects = []
        def filterProjects = []
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                authProjects << args[0]
                args[2]
            }
        }
        service.frameworkService = Mock(FrameworkService) {
            _ * filterNodeSet(_, _) >> { args ->
                filterProjects << args[1]
                def projectNodes = args[1] == 'projA' ? childNodes : parentNodes
                args[0] == null ? projectNodes : com.dtolabs.rundeck.core.common.NodeFilter.filterNodes(args[0], projectNodes)
            }
            _ * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
        }
        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:
        def newCtxt = service.createJobReferenceContext(
                se, null, context, [] as String[], filter, false, null, null, null, null,
                intersect, false, false, useChild
        )

        then:
        newCtxt.nodes.nodeNames == expectNodes as Set
        // the nested row also authorizes its outermost project (projA) in createContext, so pin only the single-project rows
        outerProject == 'projA' || authProjects.every { it == project }
        filterProjects && (filterProjects as Set) == (filterCalls as Set)

        where:
        outerProject | useChild | jobProject | filter                | jobFilter            | intersect | project | filterCalls | expectNodes
        // jobFilter 'instanceid: .*' models a referenced job whose own filter selects every child node, like the manual child job (tags: ssh)
        'projB'      | true     | 'projA'    | 'instanceid: i-0abc'  | 'instanceid: .*'     | true      | 'projA' | ['projA']   | ['web-01.example.com']
        'projB'      | true     | 'projA'    | 'instanceid: i-0abc'  | 'instanceid: .*'     | false     | 'projA' | ['projA']   | ['web-01.example.com']
        // the referenced job's own filter (i-0abc) bounds the intersection; without intersect the override filter is applied project-wide
        'projB'      | true     | 'projA'    | 'instanceid: .*'      | 'instanceid: i-0abc' | true      | 'projA' | ['projA']   | ['web-01.example.com']
        'projB'      | true     | 'projA'    | 'instanceid: .*'      | 'instanceid: i-0abc' | false     | 'projA' | ['projA']   | ['web-01.example.com', 'web-02.example.com']
        // referenced job with node dispatch off: its base set is the server node, not the project (production createContext),
        // so a cross-project intersect matches nothing and fails (manual row 6); without intersect the override filter is project-wide
        'projB'      | true     | 'projA'    | 'instanceid: i-0abc'  | null                 | true      | 'projA' | ['projA']   | []
        'projB'      | true     | 'projA'    | 'instanceid: i-0abc'  | null                 | false     | 'projA' | ['projA']   | ['web-01.example.com']
        // childNodes off: unchanged legacy behavior, parent project and parent nodes
        'projB'      | false    | 'projA'    | 'instanceid: i-0abc'  | null                 | true      | 'projB' | ['projB']   | ['vm-web-01']
        'projB'      | false    | 'projA'    | 'instanceid: i-0abc'  | null                 | false     | 'projB' | ['projB']   | ['vm-web-01']
        // referenced job in the parent's project: unchanged legacy behavior even with childNodes on
        // (intersect stays restricted to the parent step's nodes, not widened to the whole project)
        'projB'      | true     | 'projB'    | 'instanceid: .*'      | null                 | true      | 'projB' | ['projB']   | ['vm-web-01']
        'projB'      | true     | 'projB'    | 'instanceid: .*'      | null                 | false     | 'projB' | ['projB']   | ['vm-web-01', 'vm-web-02']
        // cross-project filter matching no child node: empty node set (the dispatch then fails with "No nodes matched")
        'projB'      | true     | 'projA'    | 'instanceid: nomatch' | 'instanceid: .*'     | true      | 'projA' | ['projA']   | []
        'projB'      | true     | 'projA'    | 'instanceid: nomatch' | 'instanceid: .*'     | false     | 'projA' | ['projA']   | []
        // nested chain A -> B -> B: the outermost execution is in projA, but the parent job and the referenced job
        // are both in projB, so this is a same-project reference and must keep legacy behavior.
        // (only the override step filters nodes, against the parent job's project)
        'projA'      | true     | 'projB'    | 'instanceid: .*'      | null                 | true      | 'projB' | ['projB']   | ['vm-web-01']
    }

    /**
     * Without an override filter, nodeIntersect is unchanged even when childProject is set: the referenced job's
     * node selector is intersected with the parent's nodes by name (never widened to all child nodes), and
     * authorized against the context project.
     */
    def "overrideJobReferenceNodeFilter without a filter ignores childProject, intersects with parent nodes and authorizes against the context project"() {
        given:
        def parentCtx = ExecutionContextImpl.builder()
                                            .frameworkProject('projB')
                                            .nodes(nodeSetOf(['web-01.example.com': 'i-0abc']))
                                            .build()
        def childNodes = nodeSetOf(['web-01.example.com': 'i-0abc', 'web-02.example.com': 'i-0def'])
        def childCtx = ExecutionContextImpl.builder()
                                           .frameworkProject('projB')
                                           .nodes(childNodes)
                                           .nodeSelector(SelectorUtils.nodeList(childNodes.nodeNames as List))
                                           .build()
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            1 * filterAuthorizedNodes('projB', _, _, _) >> { args -> args[2] }
        }
        service.frameworkService = Mock(FrameworkService)

        when:
        def newCtxt = service.overrideJobReferenceNodeFilter(
                null, parentCtx, childCtx, null, null, null, null, null, true, 'projA'
        )

        then:
        newCtxt.nodes.nodeNames == ['web-01.example.com'] as Set
        0 * service.frameworkService._(*_)
    }

    def "Create execution context with global vars"() {
        given:

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [a: 'b', c: 'd']
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null)
        then:
        val != null
        val.nodeSelector == null
        val.frameworkProject == "testproj"
        "testuser" == val.user
        1 == val.loglevel
        !val.executionListener
        val.dataContext.globals == [a: 'b', c: 'd']
    }

    def "Create execution context with email of user profile"() {
        given:

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }

        User user = new User(login: 'testuser', password: '12345', email: 'email@test.com')
        user.save(flush: true)

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, [:], null, null, null, null, null, null)
        then:
        val != null
        val.dataContext.job['user.email'] == user.email

        where:
        charset      | _
        null         | _
        'UTF-8'      | _
        'ISO-8859-1' | _
    }

    def "Create execution context with charset"() {
        given:

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null, null, null, null, null, charset)
        then:
        val != null
        val.charsetEncoding == charset

        where:
        charset      | _
        null         | _
        'UTF-8'      | _
        'ISO-8859-1' | _
    }

    def "validateExecution returns true when authorized"() {
        given:
        service.featureService = Mock(rundeck.services.feature.FeatureService) {
            featurePresent(Features.SCHEDULED_RUN_AUTHORIZATION) >> true
        }
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        def authContext = Mock(UserAndRolesAuthContext)
        def se = new ScheduledExecution(project: 'AProject')

        when:
        def result = service.validateExecution(se, authContext)

        then:
        1 * service.rundeckAuthContextProcessor.authorizeProjectJobAll(authContext, se, [AuthConstants.ACTION_RUN], se.project) >> true
        result
    }

    def "validateExecution returns false when unauthorized"() {
        given:
        service.featureService = Mock(rundeck.services.feature.FeatureService) {
            featurePresent(Features.SCHEDULED_RUN_AUTHORIZATION) >> true
        }
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        def authContext = Mock(UserAndRolesAuthContext)
        def se = new ScheduledExecution(project: 'AProject')

        when:
        def result = service.validateExecution(se, authContext)

        then:
        1 * service.rundeckAuthContextProcessor.authorizeProjectJobAll(authContext, se, [AuthConstants.ACTION_RUN], se.project) >> false
        !result
    }

    def "validateExecution skips ACTION_RUN check when feature disabled"() {
        given:
        service.featureService = Mock(rundeck.services.feature.FeatureService) {
            featurePresent(Features.SCHEDULED_RUN_AUTHORIZATION) >> false
        }
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        def authContext = Mock(UserAndRolesAuthContext)
        def se = new ScheduledExecution(project: 'AProject')

        when:
        def result = service.validateExecution(se, authContext)

        then:
        0 * service.rundeckAuthContextProcessor._
        result
    }

    def "delete execution unauthorized"() {
        given:

        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def auth = Mock(AuthContext)
        def execution = new Execution()

        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                auth,
                _,
                [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> false
        !result.success
        result.error == 'unauthorized'

    }

    def "delete execution authorizingProject unauthorized"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def eauth = Mock(AuthorizingExecution)
        def pauth = Mock(AuthorizingProject)

        when:
        def result = service.deleteExecution(pauth,eauth)

        then:
        1 * pauth.authorize(RundeckAccess.Project.APP_DELETE_EXECUTION)>>{
            throw new UnauthorizedAccess('delete','execution','blah')
        }
        UnauthorizedAccess t = thrown()
    }
    def "delete execution authorizingProject ok"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def execution = new Execution(
            user: 'userB',
            project: 'AProject',
            workflow: new Workflow(
                keepgoing: true,
                commands: [new CommandExec(
                    [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                )]
            ),
            )
        execution.dateStarted = new Date()
        execution.dateCompleted = new Date()
        execution.status = 'succeeded'
        assert execution.save()
        def eauth = Mock(AuthorizingExecution){
            getResource()>>execution
        }
        def pauth = Mock(AuthorizingProject)

        when:
        def result = service.deleteExecution(pauth,eauth)

        then:
        1 * pauth.authorize(RundeckAccess.Project.APP_DELETE_EXECUTION)
        1 * pauth.getAuthContext()>>Mock(UserAndRolesAuthContext){
            getUsername()>>'auser'
        }
        1 * service.logFileStorageService.getExecutionFiles(execution,_,_)>>[:]
        1 * service.reportService.deleteByExecution(execution)
        result.success
    }

    def "delete execution running"() {
        given:

        service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def auth = Mock(AuthContext)
        def execution = new Execution()
        execution.dateStarted = new Date()

        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                auth,
                _,
                [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true

        !result.success
        result.error == 'running'
    }

    def "delete execution files"() {
        given:

        service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def auth = Mock(AuthContext)
        def execution = new Execution(
                user: 'userB',
                project: 'AProject',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        execution.dateStarted = new Date()
        execution.dateCompleted = new Date()
        execution.status = 'succeeded'

        def file1 = File.createTempFile("rundeck.ExecutionServiceSpec-test", "file")
        file1.deleteOnExit()
        def file2 = File.createTempFile("rundeck.ExecutionServiceSpec-test", "file")
        file2.deleteOnExit()

        ExecutionFile executionFile1 = Mock(ExecutionFile){
            getLocalFile() >> file1
        }

        Map <String, ExecutionFile> executionFiles = ['rdlog': executionFile1,'state.json':  executionFile1]


        service.fileUploadService = Mock(FileUploadService)
        service.logFileStorageService = Mock(LogFileStorageService) {
            1 * getFileForExecutionFiletype(execution, 'rdlog', false, false) >> file1
            1 * getFileForExecutionFiletype(execution, 'rdlog', false, true) >> file1
            1 * getFileForExecutionFiletype(execution, 'state.json', false, false) >> file2
            1 * getFileForExecutionFiletype(execution, 'state.json', false, true) >> file2
            1 * getExecutionFiles(execution, [], false) >> executionFiles
            1 * removeRemoteLogFile(execution, 'rdlog') >> [started: false, error: "not found"]
            1 * removeRemoteLogFile(execution, 'state.json') >> [started: false, error: "not found"]
            0 * _(*_)
        }


        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                auth,
                _,
                [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true

        1 * service.reportService.deleteByExecution(execution)

        result.success

        !file1.exists()
        !file2.exists()
    }

    def "delete execution files failure"() {
        given:

        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        def auth = Mock(AuthContext)
        def execution = new Execution(
                user: 'userB',
                project: 'AProject',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        execution.dateStarted = new Date()
        execution.dateCompleted = new Date()
        execution.status = 'succeeded'

        def file1 = Mock(File) {
            exists() >> true
            delete() >> false
            isDirectory() >> false
        }


        ExecutionFile executionFile1 = Mock(ExecutionFile){
            getLocalFile() >> file1
        }

        Map <String, ExecutionFile> executionFiles = ['rdlog': executionFile1,'state.json':  executionFile1]

        service.fileUploadService = Mock(FileUploadService)
        service.logFileStorageService = Mock(LogFileStorageService) {
            1 * getFileForExecutionFiletype(execution, 'rdlog', false, false) >> file1
            1 * getFileForExecutionFiletype(execution, 'rdlog', false, true) >> file1
            1 * getFileForExecutionFiletype(execution, 'state.json', false, false)
            1 * getFileForExecutionFiletype(execution, 'state.json', false, true)
            1 * getExecutionFiles(execution, [], false) >> executionFiles
            1 * removeRemoteLogFile(execution, 'rdlog') >> [started: false, error: "not found"]
            1 * removeRemoteLogFile(execution, 'state.json') >> [started: false, error: "not found"]
            0 * _(*_)
        }


        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                auth,
                _,
                [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true

        1 * service.reportService.deleteByExecution(execution)

        result.success
    }

    def "delete execution job file records"() {
        given:

        service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        service.fileUploadService = Mock(FileUploadService)
        def auth = Mock(AuthContext)
        def execution = new Execution(
                user: 'userB',
                project: 'AProject',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                )
        execution.dateStarted = new Date()
        execution.dateCompleted = new Date()
        execution.status = 'succeeded'



        service.logFileStorageService = Mock(LogFileStorageService)


        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                auth,
                _,
                [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true
        1 * service.fileUploadService.deleteRecordsForExecution(execution)
        1 * service.reportService.deleteByExecution(execution)

        result.success

    }

    def "delete execution removes associated LogFileStorageRequest to avoid FK constraint"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.fileUploadService = Mock(FileUploadService)
        service.logFileStorageService = Mock(LogFileStorageService) {
            getExecutionFiles(_, _, _) >> [:]
        }
        def auth = Mock(AuthContext)
        def execution = new Execution(
            user: 'userB',
            project: 'AProject',
            workflow: new Workflow(
                keepgoing: true,
                commands: [new CommandExec(
                    [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                )]
            ),
        )
        execution.dateStarted = new Date()
        execution.dateCompleted = new Date()
        execution.status = 'succeeded'
        assert execution.save()

        def storageRequest = new LogFileStorageRequest(
            execution: execution,
            pluginName: 'test1',
            filetype: '*',
            completed: true
        )
        assert storageRequest.save()

        expect:
        LogFileStorageRequest.findByExecution(execution) != null

        when:
        def result = service.deleteExecution(execution, auth, 'bob')

        then:
        1 * service.rundeckAuthContextProcessor.authResourceForProject(_)
        1 * service.rundeckAuthContextProcessor.authorizeApplicationResourceAny(
            auth, _,
            [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true
        1 * service.reportService.deleteByExecution(execution)

        result.success
        LogFileStorageRequest.findByExecution(execution) == null
    }

    def "loadSecureOptionStorageDefaults"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec(
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                )
                        ]
                ),
                options: [
                        new Option(
                                name: 'opt1',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/opt1'
                        ),
                        new Option(
                                name: 'opt2',
                                secureInput: true,
                                secureExposed: true,
                                defaultStoragePath: 'keys/opt2'
                        )
                ]
        )
        job.save()

        Map secureOptsExposed = [:]
        secureOptsExposed.putAll(inputExposed)
        Map secureOpts = [:]
        secureOpts.putAll(inputSecure)
        def authContext = Mock(AuthContext)
        service.storageService = Mock(StorageService)


        when:
        service.loadSecureOptionStorageDefaults(job, secureOptsExposed, secureOpts, authContext)

        then:
        1 * service.storageService.storageTreeWithContext(authContext) >> Mock(KeyStorageTree) {
            hasPassword('keys/opt1') >> {
                if (hasopt1) {
                    return true
                }else{
                    return false
                }
            }
            readPassword('keys/opt1') >> {
                if (hasopt1 && readopt1) {
                    return 'newopt1'.bytes
                }
                if (!readopt1) {
                    throw new StorageException(
                            "unauthorized",
                            StorageException.Event.READ,
                            PathUtil.asPath('keys/opt1')
                    )
                }
                if (!hasopt1) {
                    throw new StorageException(
                            "not found",
                            StorageException.Event.READ,
                            PathUtil.asPath('keys/opt1')
                    )
                }
            }
            hasPassword('keys/opt2') >> {
                if (hasopt2) {
                    return true
                }else{
                    return false
                }
            }
            readPassword('keys/opt2') >> {
                if (hasopt2 && readopt2) {
                    return 'newopt2'.bytes
                }
                if (!readopt2) {
                    throw new StorageException(
                            "unauthorized",
                            StorageException.Event.READ,
                            PathUtil.asPath('keys/opt2')
                    )
                }
                if (!hasopt2) {
                    throw new StorageException(
                            "not found",
                            StorageException.Event.READ,
                            PathUtil.asPath('keys/opt2')
                    )
                }
            }
        }

        opt1result == secureOpts['opt1']
        opt2result == secureOptsExposed['opt2']

        where:
        inputExposed    | inputSecure     | opt1result | opt2result | hasopt1 | readopt1 | hasopt2 | readopt2
        [:]             | [:]             | null       | 'newopt2'  | true    | false    | true    | true
        [:]             | [:]             | null       | 'newopt2'  | false   | true     | true    | true

        [:]             | [:]             | 'newopt1'  | null       | true    | true     | false   | true
        [:]             | [:]             | 'newopt1'  | null       | true    | true     | true    | false

        [:]             | [:]             | 'newopt1'  | 'newopt2'  | true    | true     | true    | true
        [opt2: 'aval2'] | [:]             | 'newopt1'  | 'aval2'    | true    | true     | true    | true
        [:]             | [opt1: 'aval1'] | 'aval1'    | 'newopt2'  | true    | true     | true    | true

    }

    def "loadSecureOptionStorageDefaults failed required"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec(
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                )
                        ]
                ),
                options: [
                        new Option(
                                name: 'opt1',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/opt1',
                                required: true
                        )
                ]
        )
        job.save()

        Map secureOptsExposed = [:]
        secureOptsExposed.putAll(inputExposed)
        Map secureOpts = [:]
        secureOpts.putAll(inputSecure)
        def authContext = Mock(AuthContext)
        service.storageService = Mock(StorageService)


        when:
        service.loadSecureOptionStorageDefaults(job, secureOptsExposed, secureOpts, authContext, true)

        then:
        1 * service.storageService.storageTreeWithContext(authContext) >> Mock(KeyStorageTree) {
            readPassword('keys/opt1') >> {
                if (!readerr) {
                    return 'newopt1'.bytes
                }
                if (readerr) {
                    throw new StorageException(
                            "not found",
                            StorageException.Event.READ,
                            PathUtil.asPath('keys/opt1')
                    )
                }
            }

        }
        opt1result == secureOpts['opt1']
        ExecutionServiceException e = thrown()
        e.message.contains(expecterr)

        where:
        inputExposed | inputSecure | opt1result | readerr | expecterr
        [:]          | [:]         | null       | true    | 'not found'

    }

    def "validate option values, required opt with default storage"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        se.addToOptions(new Option(
                name: 'opt1',
                secureInput: true,
                secureExposed: false,
                defaultStoragePath: 'keys/opt1',
                required: true
        )
        )
        service.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> Mock(KeyStorageTree) {
                hasPassword('keys/opt1') >> true
                readPassword('keys/opt1') >> 'asdf'.bytes
            }
        }

        def authContext = Mock(UserAndRolesAuthContext)
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        expect:
        service.validateOptionValues(se, [:], authContext)

    }

    def "invalid option values, opt enforced allowed values from Remote Url"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: 'test1', enforced: true, optionValues: null)
        se.addToOptions(opt)
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        when:

        service.validateOptionValues(se, opts)

        then:
        1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_,_) >> {
            [
                    optionSelect : opt,
                    values       : remoteValues,
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }


        ExecutionServiceValidationException e = thrown()
        e.errors.containsKey('test1')


        where:
        opts                                           | remoteValues
        ['test1': 'somevalue']                         | ["A", "B", "C"]
        ['test1': 'somevalue']                         | [new JSONObject(name: "a", value:"A"), new JSONObject(name:"b", value:"B"), new JSONObject(name:"c", value:"C")]
        ['test1': 'somevalue']                         | [[name: 'bar', value:'Bar']]
    }

    def "valid option values, opt enforced allowed values from Remote Url"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: 'test1', enforced: true, optionValues: null)
        se.addToOptions(opt)
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        when:

        service.validateOptionValues(se, opts)

        then:
        1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_,_) >> {
            [
                    optionSelect : opt,
                    values       : remoteValues,
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }

        noExceptionThrown()


        where:
        opts                                           | remoteValues
        ['test1': 'Foo']                               | ["Foo", "Bar"]
        ['test1': 'A']                                 | [new JSONObject(name: "a", value:"A"), new JSONObject(name:"b", value:"B"), new JSONObject(name:"c", value:"C")]
        ['test1': 'Bar']                               | [[name: 'bar', value:'Bar']]
    }

    def "remote url option validator does not attempt to validate option values plugin values"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: 'test1', enforced: true, optionValues: null, optionValuesPluginType: 'test_opt_val_plugin')
        se.addToOptions(opt)
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        when:

        def validation = service.validateOptionValues(se, ["test":"A"])

        then:
        0 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_)
        noExceptionThrown()

    }

    def "opt enforced allowed values from Remote Url with or without default value"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: 'test1', enforced: true, defaultValue: defaultValue, optionValues: null)
        se.addToOptions(opt)
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_,_) >> {
            [
                    optionSelect : opt,
                    values       : remoteValues,
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }
        when:

        HashMap optparams = service.parseJobOptionInput([:], se, null)

        then:


        optparams[opt.name] == optValue


        where:
        defaultValue | optValue                                       | remoteValues
        "B"          | "B"                                            | [new JSONObject(name: "a", value:"A", selected: true), new JSONObject(name:"b", value:"B"), new JSONObject(name:"c", value:"C")]
        null         | "A"                                            | [new JSONObject(name: "a", value:"A", selected: true), new JSONObject(name:"b", value:"B"), new JSONObject(name:"c", value:"C")]
        null         | null                                           | ['A','B','C']

    }

    def "validate option values, required opt with default storage, value missing"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        se.addToOptions(new Option(
                name: 'opt1',
                secureInput: true,
                secureExposed: false,
                defaultStoragePath: 'keys/opt1',
                required: true
        )
        )
        service.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> Mock(KeyStorageTree) {
                hasPassword('keys/opt1') >> false
                readPassword('keys/opt1') >> {
                    throw new StorageException("bogus", StorageException.Event.READ, PathUtil.asPath('keys/opt1'))
                }
            }
        }
        def authContext = Mock(UserAndRolesAuthContext)
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        service.validateOptionValues(se, [:], authContext)

        then:
        ExecutionServiceValidationException e = thrown()
        e.errors.containsKey('opt1')

    }

    def "validate option values, regex"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        se.addToOptions(new Option(name: 'test1', enforced: false))
        se.addToOptions(new Option(name: 'test2', enforced: false, regex: '.*abc.*'))
        se.addToOptions(new Option(name: 'test3', enforced: false, regex: 'shampoo[abc].*'))
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        validation

        where:
        opts                                           | _
        ['test1': 'some value']                        | _
        ['test1': 'some value', 'test2': 'abc']        | _
        ['test1': 'some value', 'test2': 'abcdefg']    | _
        ['test1': 'some value', 'test2': 'xyzabcdefg'] | _
        ['test3': 'shampooa']                          | _
        ['test3': 'shampoob']                          | _
        ['test3': 'shampooc']                          | _
        ['test3': 'shampoocxyz234']                    | _
    }

    def "validate option values, regex failure"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        se.addToOptions(new Option(name: 'test1', enforced: false))
        se.addToOptions(new Option(name: 'test2', enforced: false, regex: '.*abc.*'))
        se.addToOptions(new Option(name: 'test3', enforced: false, regex: 'shampoo[abc].*'))

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.regex.invalid'

        where:
        opts                  | _
        ['test2': 'xyz']      | _
        ['test3': 'shampooz'] | _
    }

    def "validate option values, regex failure but success for multivalued option"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        se.addToOptions(new Option(name: 'test3', enforced: false, regex: 'shampoo[abc].*'))
        se.addToOptions(new Option(name: 'test4', enforced: false, multivalued: true, regex: 'shampoo[abc].*'))

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.regex.invalid'

        where:
        opts                                                     | _
        ['test3': 'shampooz', 'test4': ['shampooa', 'shampoob']] | _
    }

    private void stubProjectOptionPattern(String pattern) {
        service.frameworkService = Mock(FrameworkService) {
            getProjectProperties('AProject') >> [(AppConstants.PROJECT_OPTION_INPUT_DEFAULT_PATTERN): pattern]
        }
        service.configurationService = Mock(ConfigurationService) {
            getString(AppConstants.SYSTEM_OPTION_INPUT_DEFAULT_PATTERN, null) >> null
        }
    }

    def "validate option values, default input pattern valid"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false))
        stubProjectOptionPattern('[A-Za-z0-9]+')

        when:
        def validation = service.validateOptionValues(se, opts)

        then:
        validation

        where:
        opts                  | _
        ['test1': 'abc123']   | _
        ['test1': 'PlainVal'] | _
    }

    def "validate option values, invalid configured pattern fails closed (RUN-4693)"() {
        given: 'a configured default input pattern that is not a valid regex (operator typo)'
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false))
        stubProjectOptionPattern('[unclosed')

        when: 'a value is validated'
        service.validateOptionValues(se, ['test1': 'anything'])

        then: 'the execution is blocked rather than silently allowed (control not disabled)'
        ExecutionServiceValidationException e = thrown()
        e.message.contains('misconfigured')
    }

    def "validate option values, default input pattern failure"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false))
        stubProjectOptionPattern('[A-Za-z0-9]+')
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }

        when:
        service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.default.pattern.invalid'

        where:
        opts                          | _
        ['test1': '"; id; echo "']    | _
        ['test1': 'a b']              | _
        ['test1': 'foo|whoami']       | _
    }

    def "validate option values, default input pattern skipped when option has own regex"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        // own regex allows spaces; default pattern would reject them - own regex must win
        se.addToOptions(new Option(name: 'test1', enforced: false, regex: '.*'))
        stubProjectOptionPattern('[A-Za-z0-9]+')

        when:
        def validation = service.validateOptionValues(se, ['test1': 'has spaces'])

        then:
        validation
    }

    def "validate option values, default input pattern skipped for enforced option"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        final Option option = new Option(name: 'test1', enforced: true)
        option.valuesList = 'a b,c'
        se.addToOptions(option)
        stubProjectOptionPattern('[A-Za-z0-9]+')

        when:
        // 'a b' contains a space (would fail the default pattern) but is an allowed enforced value
        def validation = service.validateOptionValues(se, ['test1': 'a b'])

        then:
        validation
    }

    def "validate option values, default input pattern applies to enforced option when remote values fail to load"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        // enforced option with no static values (dynamic remote dropdown)
        se.addToOptions(new Option(name: 'test1', enforced: true))
        stubProjectOptionPattern('[A-Za-z0-9]+')
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }
        // remote value load errors → opt.optionValues stays null, so the enforced check can't fire
        service.scheduledExecutionService = Mock(ScheduledExecutionService) {
            loadOptionsRemoteValues(*_) >> [err: 'remote load failed']
        }

        when: 'a run-user supplies a value with shell metacharacters'
        service.validateOptionValues(se, ['test1': '"; id; echo "'])

        then: 'it falls through to the default allowlist and is rejected (fail-closed)'
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.default.pattern.invalid'
    }

    def "validate option values, enforced option with its own regex now validates the regex"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        // enforced AND has a regex; 'a b' is an allowed value but violates the regex (space)
        final Option option = new Option(name: 'test1', enforced: true, regex: '[A-Za-z0-9]+')
        option.valuesList = 'a b,c'
        se.addToOptions(option)
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }

        when: 'a value that is in the enforced list but violates the regex'
        service.validateOptionValues(se, ['test1': 'a b'])

        then: 'the per-option regex is now enforced even though the option is enforced'
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.regex.invalid'
    }

    def "validate option values, default input pattern does not apply to typeFile options"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        // a plain option (triggers pattern resolution) plus a typeFile option that must be exempt
        se.addToOptions(new Option(name: 'plain', enforced: false))
        se.addToOptions(new Option(name: 'thefile', enforced: false, optionType: 'file'))
        stubProjectOptionPattern('[A-Za-z0-9]+')
        service.fileUploadService = Mock(FileUploadService) {
            validateFileRefForJobOption(*_) >> [valid: true]
        }

        when: 'the file-ref value contains dashes (would fail the pattern) while the plain value is clean'
        def validation = service.validateOptionValues(se, ['plain': 'clean', 'thefile': 'abc-123-def-456'])

        then: 'the typeFile option is exempt from the allowlist and validation passes'
        validation
    }

    def "validate option values does NOT validate options not declared on the job (RUN-4693 #4 characterization)"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'declared', enforced: false))
        stubProjectOptionPattern('[A-Za-z0-9]+')   // a strict allowlist IS configured

        when: 'the request injects an option that does not exist in the job definition, with shell metacharacters'
        def validation = service.validateOptionValues(se, ['declared': 'clean', 'ghost': '"; id; echo "'])

        then: 'validateOptionValues only iterates declared options, so the injected option bypasses validation entirely (current behavior)'
        validation
    }

    def "generateJobArgline carries through options not declared on the job (RUN-4693 #4 characterization)"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'declared', enforced: false))

        when: 'opts include a declared option plus an injected one not in the job definition'
        String argline = ExecutionService.generateJobArgline(se, [declared: 'x', ghost: 'y'])

        then: 'the injected option is preserved in the generated argline (passthrough "to preserve information")'
        argline == '-declared x -ghost y'
    }

    def "validate option values, default input pattern multivalued failure"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false, multivalued: true, delimiter: ','))
        stubProjectOptionPattern('[A-Za-z0-9]+')
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }

        when:
        service.validateOptionValues(se, ['test1': 'ok1,bad value,ok2'])

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.default.pattern.values'
    }

    def "validate option values, default input pattern multivalued with no delimiter validates whole value (no NPE)"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        // multivalued option without a delimiter configured (delimiter is nullable in the domain)
        se.addToOptions(new Option(name: 'test1', enforced: false, multivalued: true, delimiter: null))
        stubProjectOptionPattern('[A-Za-z0-9]+')
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }

        when:
        service.validateOptionValues(se, ['test1': 'bad value'])

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.default.pattern.values'
    }

    def "validate option values, default input pattern from system config fallback"() {
        given:
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false))
        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> { it[0] }
        }
        service.frameworkService = Mock(FrameworkService) {
            getProjectProperties('AProject') >> [:]
        }
        service.configurationService = Mock(ConfigurationService) {
            getString(AppConstants.SYSTEM_OPTION_INPUT_DEFAULT_PATTERN, null) >> '[A-Za-z0-9]+'
        }

        when:
        service.validateOptionValues(se, ['test1': 'bad value'])

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.default.pattern.invalid'
    }

    def "validate option values, blank default input pattern is ignored"() {
        given: 'a blank/whitespace pattern means the control is simply not configured'
        ScheduledExecution se = new ScheduledExecution(project: 'AProject')
        se.addToOptions(new Option(name: 'test1', enforced: false))
        stubProjectOptionPattern(pattern)

        when:
        def validation = service.validateOptionValues(se, ['test1': 'any value ; here'])

        then: 'validation is not applied (an invalid — non-blank — pattern is handled separately, fail-closed)'
        validation

        where:
        pattern    | _
        ''         | _
        '   '      | _
    }

    def "validate option values, enforced valid"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: true)
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)

        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        validation

        where:
        opts             | _
        ['test1': 'a']   | _
        ['test1': 'b']   | _
        ['test1': 'abc'] | _
    }

    def "validate option values, enforced invalid"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: true)
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.allowed.invalid'

        where:
        opts                    | _
        ['test1': 'x']          | _
        ['test1': 'y']          | _
        ['test1': 'x,y']        | _
        ['test1': 'some value'] | _
    }

    def "validate option values, enforced valid multivalue"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: true, multivalued: true, delimiter: ',')
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)

        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        validation

        where:
        opts                         | _
        ['test1': 'a,b']             | _
        ['test1': ['a', 'b']]        | _
        ['test1': 'b,']              | _
        ['test1': 'abc,a,b']         | _
        ['test1': ['abc', 'a', 'b']] | _
    }

    def "validate option values, enforced invalid multivalue"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: true, multivalued: true, delimiter: ',')
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.allowed.values'

        where:
        opts                            | _
        ['test1': 'blah']               | _
        ['test1': 'a,blah']             | _
        ['test1': ['a', 'blah']]        | _
        ['test1': 'blah,']              | _
        ['test1': 'abc,a,blah']         | _
        ['test1': ['abc', 'a', 'blah']] | _
    }

    def "validate option values, enforced valid multivalue regex"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: true, multivalued: true, delimiter: ' ', regex: '^[abc]+$')
        se.addToOptions(option)

        service.scheduledExecutionService = Mock(ScheduledExecutionService)

        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_,_) >> {
            [
                    optionSelect : option,
                    values       : [],
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }

        validation

        where:
        opts                           | _
        ['test1': 'abc']               | _
        ['test1': 'abc abccaba']       | _
        ['test1': ['abc']]             | _
        ['test1': ['abc', 'abcaccab']] | _
    }

    def "validate option values, enforced invalid multivalue regex"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', enforced: false, multivalued: true, delimiter: ' ', regex: '^[abc]+$')
        option.delimiter = ' '
        se.addToOptions(option)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.regex.values'

        where:
        opts                              | _
        ['test1': 'abcd']                 | _
        ['test1': 'abc abccabazzz']       | _
        ['test1': ['abczz']]              | _
        ['test1': ['abc', 'abcaccabzzz']] | _
    }

    def "validate option values, required valid"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', required: true)
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)

        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        validation

        where:
        opts                    | _
        ['test1': 'x']          | _
        ['test1': 'y']          | _
        ['test1': 'x,y']        | _
        ['test1': 'some value'] | _
    }

    def "validate option values, required invalid"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        final Option option = new Option(name: 'test1', required: true)
        option.valuesList = 'a,b,abc'
        se.addToOptions(option)
        final Option option2 = new Option(name: 'test2', required: true)
        se.addToOptions(option2)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == 'domain.Option.validation.required'


        where:
        opts           | missingkey
        ['test2': 'a'] | 'test1'
        ['test1': 'a'] | 'test2'
    }

    def "validate option values, file type required"() {
        given:
        ScheduledExecution se = new ScheduledExecution(uuid: 'asdf')
        final Option option = new Option(name: 'test1', required: true, optionType: 'file')
        se.addToOptions(option)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        service.fileUploadService = Mock(FileUploadService) {
            0 * validateFileRefForJobOption('aref', 'asdf', 'test1') >> [
                    valid: false
            ]
        }
        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == message


        where:
        opts           | message
        ['test2': 'a'] | 'domain.Option.validation.required'
    }

    def "validate option values, file type not valid"() {
        given:
        ScheduledExecution se = new ScheduledExecution(uuid: 'asdf')
        final Option option = new Option(name: 'test1', required: true, optionType: 'file')
        se.addToOptions(option)

        service.messageSource = Mock(MessageSource) {
            getMessage(_, _, _) >> {
                it[0]
            }
        }
        service.fileUploadService = Mock(FileUploadService) {
            1 * validateFileRefForJobOption('aref', 'asdf', 'test1', false) >> [
                    valid: false, error: ecode, args: []
            ]
        }

        when:

        def validation = service.validateOptionValues(se, opts)

        then:
        ExecutionServiceException e = thrown()
        e.message == message


        where:
        opts              | ecode       | message
        ['test1': 'aref'] | 'fileerror' | 'domain.Option.validation.file.fileerror'
        ['test1': 'aref'] | 'invalid'   | 'domain.Option.validation.file.invalid'
    }

    def "filter opts params string"() {
        given:
        def params = [
                'option.opt1': 'abc',
                'option.opt2': 'def'
        ]
        when:
        def result = ExecutionService.filterOptParams(params)

        then:
        'abc' == result.opt1
        'def' == result.opt2

    }

    def "filter opts params list"() {
        given:
        def params = [
                'option.opt1': ['abc', ''],
                'option.opt2': (['def', 'ghi'] as Set)
        ]
        when:
        def result = ExecutionService.filterOptParams(params)

        then:
        ['abc'] == result.opt1
        ['def', 'ghi'] == result.opt2

    }

    def "filter opts params string array"() {
        String[] strings = ['abc', '']
        String[] strings2 = ['def', 'ghi']
        given:
        def params = [
                'option.opt1': strings,
                'option.opt2': strings2
        ]
        when:
        def result = ExecutionService.filterOptParams(params)

        then:
        ['abc'] == result.opt1
        ['def', 'ghi'] == result.opt2

    }

    def "filter opts params incorrect type"() {
        given:
        def params = [
                'option.opt1': 123,
                'option.opt2': new Object(),
        ]
        when:
        def result = ExecutionService.filterOptParams(params)

        then:
        0 == result.size()
        null == result.opt1
        null == result.opt2

    }

    def "can read storage password"() {
        given:
        AuthContext context = Mock(AuthContext)
        service.storageService = Mock(StorageService)

        when:
        def result = service.canReadStoragePassword(context, path, false)

        then:
        service.storageService.storageTreeWithContext(context) >> Mock(KeyStorageTree) {
            1 * hasPassword(path) >> {
                if (throwsexception) {
                    throw new StorageException(StorageException.Event.READ, PathUtil.asPath(path))
                }
                'data'.bytes
            }
        }
        result == canread

        where:
        path                 | throwsexception | canread
        'keys/test/password' | false           | true
        'keys/test/password' | true            | false

    }

    def "can read storage password with unchecked plugin error"() {
        given:
        AuthContext context = Mock(AuthContext)
        service.storageService = Mock(StorageService)
        def tree = Mock(KeyStorageTree)
        service.storageService.storageTreeWithContext(context) >> tree
        tree.hasPassword(path) >> { throw plugError }

        when: "failIfMissing is false"
        def result = service.canReadStoragePassword(context, path, false)

        then: "the error is treated as not readable"
        !result

        when: "failIfMissing is true"
        service.canReadStoragePassword(context, path, true)

        then: "the exception names the path and the plugin error, and keeps the cause"
        ExecutionServiceException e = thrown()
        e.message.contains(path)
        e.message.contains('Key Storage plugin error (NullPointerException)')
        e.message.contains(expectedDetail)
        e.cause.is(plugError)

        where:
        path                 | plugError                              | expectedDetail
        'keys/test/password' | new NullPointerException('plugin boom') | 'plugin boom'
        'keys/test/password' | new NullPointerException()              | 'no message'
    }

    def "loadSecureOptionStorageDefaults unchecked plugin error from #failingCall"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocRemoteString: 'test buddy')]
                ),
                options: [
                        new Option(
                                name: 'opt1',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/opt1',
                                required: true
                        ),
                        new Option(
                                name: 'opt2',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/opt2',
                                required: false
                        )
                ]
        )
        def authContext = Mock(AuthContext)
        service.storageService = Mock(StorageService)
        def tree = Mock(KeyStorageTree)
        service.storageService.storageTreeWithContext(authContext) >> tree
        tree.hasPassword('keys/opt2') >> true
        tree.readPassword('keys/opt2') >> 'value2'.bytes
        if (failingCall == 'hasPassword') {
            tree.hasPassword('keys/opt1') >> { throw plugError }
        } else {
            tree.hasPassword('keys/opt1') >> true
            tree.readPassword('keys/opt1') >> { throw plugError }
        }

        when: "failIfMissingRequired is false"
        Map secureOpts = [:]
        List<String> jobLogWarnings = []
        service.loadSecureOptionStorageDefaults(
                job, [:], secureOpts, authContext, false, null, null, null, { String msg -> jobLogWarnings << msg }
        )

        then: "the failing option is left unset, the other default still loads, and the failure goes to the job log"
        noExceptionThrown()
        !secureOpts.containsKey('opt1')
        secureOpts['opt2'] == 'value2'
        jobLogWarnings.size() == 1
        jobLogWarnings[0].contains("Option 'opt1'")
        jobLogWarnings[0].contains('keys/opt1')
        jobLogWarnings[0].contains('Key Storage plugin error (NullPointerException)')
        jobLogWarnings[0].contains(expectedDetail)

        when: "failIfMissingRequired is true"
        service.loadSecureOptionStorageDefaults(job, [:], [:], authContext, true)

        then: "the required option fails with its name, the path and the plugin error"
        ExecutionServiceException e = thrown()
        e.message.contains("Required option 'opt1'")
        e.message.contains('keys/opt1')
        e.message.contains('Key Storage plugin error (NullPointerException)')
        e.message.contains(expectedDetail)

        where:
        failingCall   | plugError                               | expectedDetail
        'hasPassword' | new NullPointerException('plugin boom') | 'plugin boom'
        'hasPassword' | new NullPointerException()              | 'no message'
        'readPassword' | new NullPointerException('plugin boom') | 'plugin boom'
        'readPassword' | new NullPointerException()              | 'no message'
    }

    def "list now running project"() {
        given:
        def query = new QueueQuery()
        query.projFilter = 'AProject'
        def exec = new Execution(
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'userB',
                project: 'AProject'
        ).save()
        def exec2 = new Execution(
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'user',
                project: 'BProject'
        ).save()
        service.configurationService = Mock(ConfigurationService)
        when:
        def result = service.queryQueue(query)

        then:
        1 == result.total
        1 == result.nowrunning.size()

    }

    def "list now running excludes the given execution types from both the list and the total"() {
        given:
        def query = new QueueQuery()
        query.projFilter = 'AProject'
        query.excludeExecutionTypeFilter = [ExecutionTypes.ADHOC_STEP]
        [ExecutionTypes.ADHOC_STEP, ExecutionTypes.ADHOC_STEP, ExecutionTypes.USER, null].each { type ->
            new Execution(
                    dateStarted: new Date(),
                    dateCompleted: null,
                    user: 'userB',
                    project: 'AProject',
                    executionType: type
            ).save()
        }
        service.configurationService = Mock(ConfigurationService)

        when:
        def result = service.queryQueue(query)

        then: 'the paging total agrees with the rows listed, keeping rows with no type'
        2 == result.nowrunning.size()
        2 == result.total
    }

    @Unroll
    def "list should not consider postponed runs as running filter: considerPostpone: #considerPostponedRunsAsRunningFilter, nowRunning: #nowrunning"() {
        given:
        def query = new QueueQuery()
        Date now = new Date()
        Date future = now
        use(TimeCategory) {
            future = future + 1.days
            now = now - 1.hours
        }
        query.projFilter = 'AProject'
        query.runningFilter = 'running'
        query.considerPostponedRunsAsRunningFilter = considerPostponedRunsAsRunningFilter
        def exec = new Execution(
                dateStarted: now,
                dateCompleted: null,
                user: 'userB',
                project: 'AProject',
                status: status
        ).save()
        def exec2 = new Execution(
                dateStarted: future,
                dateCompleted: null,
                user: 'user',
                project: 'AProject',
                status: 'scheduled'
        ).save()
        def exec3 = new Execution(
                dateStarted: now,
                dateCompleted: null,
                user: 'user',
                project: 'AProject',
                status: 'queued'
        ).save()
        service.configurationService = Mock(ConfigurationService)

        when:
        def result = service.queryQueue(query)

        then:
        nowrunning == result.total
        nowrunning == result.nowrunning.size()

        where:
        considerPostponedRunsAsRunningFilter | nowrunning | status
        true                                 | 3          | null
        true                                 | 3          | 'scheduled'
        true                                 | 3          | 'queued'
        false                                | 1          | null
        false                                | 0          | 'scheduled'
        false                                | 0          | 'queued'
    }

    def "list now running for project includes scheduled"() {
        given:
        def query = new QueueQuery()
        query.projFilter = 'AProject'
        Calendar cal = Calendar.getInstance()
        cal.add(Calendar.MINUTE, 45)
        def exec = new Execution(
                dateStarted: cal.getTime(),
                dateCompleted: null,
                user: 'userB',
                project: 'AProject'
        ).save()
        service.configurationService = Mock(ConfigurationService)

        when:
        def result = service.queryQueue(query)

        then:
        'scheduled' == exec.getExecutionState()
        1 == result.total
        1 == result.nowrunning.size()

    }

    def "list now running all projects"() {
        given:
        def query = new QueueQuery()
        query.projFilter = '*'
        def exec = new Execution(
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'userB',
                project: 'AProject'
        ).save()
        def exec2 = new Execution(
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'user',
                project: 'BProject'
        ).save()
        service.configurationService = Mock(ConfigurationService)

        when:
        def result = service.queryQueue(query)

        then:
        2 == result.total
        2 == result.nowrunning.size()

    }

    def "list now running multiple projects"() {
        given:
            def query = new QueueQuery()
            query.projFilter = 'AProject,BProject'
            def exec = new Execution(
                    dateStarted: new Date(),
                    dateCompleted: null,
                    user: 'userB',
                    project: 'AProject'
            ).save(flush: true)
            def exec2 = new Execution(
                    dateStarted: new Date(),
                    dateCompleted: null,
                    user: 'user',
                    project: 'BProject'
            ).save(flush: true)
            def exec3 = new Execution(
                    dateStarted: new Date(),
                    dateCompleted: null,
                    user: 'user',
                    project: 'CProject'
            ).save(flush: true)
            service.configurationService = Mock(ConfigurationService)

        when:
            def result = service.queryQueue(query)

        then:
            exec
            exec2
            exec3
            2 == result.total
            2 == result.nowrunning.size()

    }

    @Unroll
    def "should scheduleAdHocJob with runAtTime"() {
        given:
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            authorizeProjectJobAll(*_) >> true
        }

        Date scheduleDate = createDate(2080, Calendar.JULY, 5, 16, 05, 45, 'Z')
        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> executionsAreActive
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
            getRoles() >> (['c', 'd'] as Set)
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: hasSchedule,
                        scheduleEnabled: scheduleEnabled,
                        executionEnabled: executionEnabled,
                        userRoleList: 'a,b'
                )
        ).save()
        Map params = [runAtTime: "2080-07-05T16:05:45.000+0000"]

        when:
        def result = service.scheduleAdHocJob(job, authContext, "user1", params)

        then:
        1 * service.scheduledExecutionService.scheduleAdHocJob(*_) >> { args ->
            final Date startDate    = args[6]
            // The start time may differ slightly (milliseconds)
            assert startDate.getTime() - scheduleDate.getTime() <= 500 ||
                startDate.getTime() - scheduleDate.getTime() >= -500
            return scheduleDate
        }
        result.nextRun.getTime() == scheduleDate.getTime()
        result.execution != null
        result.execution.user == 'user1'
        result.execution.userRoles == ['c', 'd']


        where:
        executionsAreActive | scheduleEnabled | executionEnabled | hasSchedule | expectScheduled
        true                | true            | true             | true        | true
    }

    @Unroll
    def "should not scheduleAdHocJob if no date/time"() {
        given:
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
            }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> executionsAreActive
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: hasSchedule,
                        scheduleEnabled: scheduleEnabled,
                        executionEnabled: executionEnabled,
                        userRoleList: 'a,b'
                )
        ).save()

        when:
        def result = service.scheduleAdHocJob(job, authContext, "user1", [:])

        then:
        result.success == false
        result.error == "failed"
        result.message == "A date and time is required to schedule a job"
        result.failed == true

        where:
        executionsAreActive | scheduleEnabled | executionEnabled | hasSchedule | expectScheduled
        true                | true            | true             | true        | true
    }

    @Unroll
    def "should not scheduleAdHocJob with time in past"() {
        given:
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
            }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> executionsAreActive
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: hasSchedule,
                        scheduleEnabled: scheduleEnabled,
                        executionEnabled: executionEnabled,
                        userRoleList: 'a,b'
                )
        ).save()
        def Map params  = [runAtTime: "1999-01-01T01:02:42.000+0000"]

        when:
        def result = service.scheduleAdHocJob(job, authContext, "user1", params)

        then:
        result.success == false
        result.error == "failed"
        result.message == "A job cannot be scheduled for a time in the past"
        result.failed == true

        where:
        executionsAreActive | scheduleEnabled | executionEnabled | hasSchedule | expectScheduled
        true                | true            | true             | true        | true
    }

    @Unroll
    def "should scheduleAdHocJob with alternative ISO 8601 date"() {
        given:
        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
            }
        Date scheduleDate = createDate(2200, Calendar.JANUARY, 1, 12, 43, 10, 'Z')

        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> executionsAreActive
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: hasSchedule,
                        scheduleEnabled: scheduleEnabled,
                        executionEnabled: executionEnabled,
                        userRoleList: 'a,b'
                )
        ).save()
        def Map params  = [runAtTime: runAtTime]

        when:
        def result = service.scheduleAdHocJob(job, authContext, "user1", params)

        then:
        1 * service.scheduledExecutionService.scheduleAdHocJob(*_) >> { args ->
            final Date startDate    = args[6]
            // The start time may differ slightly (milliseconds)
            assert startDate.getTime() - scheduleDate.getTime() <= 1000 &&
                startDate.getTime() - scheduleDate.getTime() >= -1000
            return scheduleDate
        }
        result.nextRun.getTime() == scheduleDate.getTime()

        where:
        runAtTime                       | executionsAreActive | scheduleEnabled | executionEnabled | hasSchedule | expectScheduled
        "2200-01-01T12:43:10.000+00:00" | true                | true            | true             | true        | true
        "2200-01-01T12:43:10.000Z"      | true                | true            | true             | true        | true
        "2200-01-01T12:43:10+00:00"     | true                | true            | true             | true        | true
        "2200-01-01T12:43:10Z"          | true                | true            | true             | true        | true
        "2200-01-01T18:13:10+05:30"     | true                | true            | true             | true        | true
        "2200-01-01T18:13:10.000+05:30" | true                | true            | true             | true        | true
        "2200-01-01T09:13:10-03:30"     | true                | true            | true             | true        | true
        "2200-01-01T09:13:10.000-03:30" | true                | true            | true             | true        | true
    }

    private Date createDate(
            int year,
            int month,
            int dayOfMonth,
            int hour,
            int minute,
            int second,
            String zoneId = 'Z'
    )
    {
        def cal = GregorianCalendar.getInstance(TimeZone.getTimeZone(ZoneId.of(zoneId)))
        cal.set(Calendar.YEAR, year)
        cal.set(Calendar.MONTH, month)
        cal.set(Calendar.DAY_OF_MONTH, dayOfMonth)
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, second)

        Date.from(cal.toInstant())
    }

    @Unroll
    def "parseRunAt alternative ISO 8601 date"() {
        given:

        Date expectedDate = new Date(7258164190000)

        when:
        def parsedDate = service.parseRunAtTime(runAtTime)

        then:
        // The start time may differ slightly (milliseconds)
        assert parsedDate.time - expectedDate.time <= 1000 && parsedDate.time - expectedDate.time >= -1000

        where:
        runAtTime                       | _
        "2200-01-01T12:43:10.000+00:00" | _
        "2200-01-01T12:43:10.000Z"      | _
        "2200-01-01T12:43:10+00:00"     | _
        "2200-01-01T12:43:10Z"          | _
        "2200-01-01T18:13:10+05:30"     | _
        "2200-01-01T18:13:10.000+05:30" | _
        "2200-01-01T09:13:10-03:30"     | _
        "2200-01-01T09:13:10.000-03:30" | _
    }

    @Unroll
    def "should not scheduleAdHocJob with invalid ISO 8601 date"() {
        given:

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            authorizeProjectJobAll(*_) >> true
        }
        service.configurationService = Stub(ConfigurationService) {
            isExecutionModeActive() >> executionsAreActive
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: hasSchedule,
                        scheduleEnabled: scheduleEnabled,
                        executionEnabled: executionEnabled,
                        userRoleList: 'a,b'
                )
        ).save()
        def Map params  = [runAtTime: time]

        when:
        def result = service.scheduleAdHocJob(job, authContext, "user1", params)

        then:
        result.success == false
        result.error == "failed"
        result.message ==~ /^Invalid date.*$/
        result.failed == true

        where:
        time                               | executionsAreActive | scheduleEnabled | executionEnabled | hasSchedule | expectScheduled
        "01/01/2001 10:11:12.000000 +0000" | true                | true            | true             | true        | true
        "0000-00-00 00:00:00.000+0000"     | true                | true            | true             | true        | true
        "2080-01-01T01:00:01.000"          | true                | true            | true             | true        | true
        "2200-01-01 18:13:10.000 +05:30"   | true                | true            | true             | true        | true
        "2080-01-01 01:00:01.000 -03:30"   | true                | true            | true             | true        | true
    }

    @Unroll
    def "abort execution"() {
        given:
        def serverUuid='541bf763-39a6-44ff-8c68-c9d53f6eec33'
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        service.metricService = Mock(MetricService)
        service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        service.reportService = Mock(ReportService)
        service.notificationService = Mock(NotificationService)
        service.workflowService = Mock(WorkflowService)
        def job = new ScheduledExecution(
                createJobParams(
                        scheduled: false,
                        scheduleEnabled: true,
                        executionEnabled: true,
                        userRoleList: 'a,b'
                )
        ).save()

        def e = new Execution(
                scheduledExecution: job,
                dateStarted: new Date(),
                dateCompleted: null,
                user: 'userB',
                project: 'AProject',
                status: isadhocschedule ? 'scheduled' : null,
                serverNodeUUID: (cmatch ? null : serverUuid),
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ).save(),
                ).save(flush: true)
        def user = 'userB'
        def auth = Mock(AuthContext)
        service.configurationService = Mock(ConfigurationService) {
            getString('executionService.startup.cleanupStatus', _) >> 'incompletestatus'
        }
        def seventBus = new SynchronousEventBus()
        service.setTargetEventBus(seventBus)
        if(!cmatch) {
            seventBus.subscribe("cluster.abortExecution") { eventData ->
                println "received event data: ${eventData}"
                return [:]
            }
        }
        boolean receivedAbortEvent = false
        seventBus.subscribe(ExecutionConstants.ABORT_EVENT) { eventData ->
            receivedAbortEvent = true
        }

        def myCriteria = new Expando();
        myCriteria.get = {Closure cls -> return null}
        Execution.metaClass.static.createCriteria = {myCriteria }

        when:
        def result = service.abortExecution(job, e, user, auth, asuser, forced)

        then:
        Execution.withSession {session->
            session.flush()
            e.refresh()
        }
        receivedAbortEvent
        e.id != null
        result.abortstate == eAbortstate
        result.jobstate == eJobstate
        result.reason == reason
        e.status == (isadhocschedule&&wasScheduledPreviously?'scheduled':estatus)
        e.cancelled == ecancelled
        e.abortedby==(cmatch?(asuser?:'userB'):null)

        1 * service.scheduledExecutionService.getJobIdent(job, e) >> [jobname: 'test', groupname: 'testgroup']
        1 * service.rundeckAuthContextProcessor.authorizeProjectExecutionAll(auth, e, [AuthConstants.ACTION_KILL]) >> true
        if(asuser) {
            1 * service.rundeckAuthContextProcessor.authorizeProjectExecutionAll(auth, e, [AuthConstants.ACTION_KILLAS]) >> true
        }
        1 * service.frameworkService.isClusterModeEnabled() >> iscluster
        if(cmatch) {
            1 * service.scheduledExecutionService.findExecutingQuartzJob(job, e) >>
                    (wasScheduledPreviously ? 'unique-id' : null)
            1 * service.scheduledExecutionService.interruptJob(_, 'test', 'testgroup', isadhocschedule) >>
                    didinterrupt
        }
        _ * service.reportService.reportExecutionResult(_) >> [:]


        where:
        isadhocschedule | wasScheduledPreviously | didinterrupt | iscluster | cmatch | forced | eAbortstate | eJobstate| estatus            | ecancelled | asuser  |reason
        true            | true                   | true         | false     | true   | false  | 'pending'   | 'running'| 'false'            | false      | null    | null
        true            | true                   | true         | false     | true   | false  | 'pending'   | 'running'| 'false'            | false      | 'userC' | null
        false           | true                   | true         | false     | true   | false  | 'pending'   | 'running'| null               | false      | null    | null
        false           | true                   | true         | false     | true   | false  | 'pending'   | 'running'| null               | false      | 'userC' | null
        true            | false                  | true         | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | null    | null
        true            | false                  | true         | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | 'userC' | null
        false           | false                  | true         | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | null    | null
        false           | false                  | true         | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | 'userC' | null
        true            | true                   | false        | false     | true   | false  | 'failed'    | 'running'| 'false'            | false      | null    | 'Unable to interrupt the running job'
        true            | true                   | false        | false     | true   | false  | 'failed'    | 'running'| 'false'            | false      | 'userC' | 'Unable to interrupt the running job'
        false           | true                   | false        | false     | true   | false  | 'failed'    | 'running'| null               | false      | null    | 'Unable to interrupt the running job'
        false           | true                   | false        | false     | true   | false  | 'failed'    | 'running'| null               | false      | 'userC' | 'Unable to interrupt the running job'
        true            | false                  | false        | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | null    | null
        true            | false                  | false        | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | 'userC' | null
        false           | false                  | false        | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | null    | null
        false           | false                  | false        | false     | true   | false  | 'aborted'   | 'aborted'| 'false'            | true       | 'userC' | null
        true            | true                   | true         | true      | true   | false  | 'pending'   | 'running'| 'false'            | false      | null    | null
        true            | true                   | true         | true      | true   | false  | 'pending'   | 'running'| 'false'            | false      | 'userC' | null
        true            | true                   | true         | true      | false  | false  | 'failed'    | 'running'| 'false'            | false      | null    | 'Execution is running on a different cluster server: 541bf763-39a6-44ff-8c68-c9d53f6eec33'
        true            | true                   | true         | true      | false  | false  | 'failed'    | 'running'| 'false'            | false      | 'userC' | 'Execution is running on a different cluster server: 541bf763-39a6-44ff-8c68-c9d53f6eec33'
        false           | true                   | false        | false     | true   | true   | 'aborted'   | 'aborted'| 'incompletestatus' | false      | null    | 'Marked as incompletestatus'
        false           | true                   | false        | false     | true   | true   | 'aborted'   | 'aborted'| 'incompletestatus' | false      | 'userC' | 'Marked as incompletestatus'
        false           | false                  | false        | false     | true   | true   | 'aborted'   | 'aborted'| 'incompletestatus' | false      | null    | 'Marked as incompletestatus'
        false           | false                  | false        | false     | true   | true   | 'aborted'   | 'aborted'| 'incompletestatus' | false      | 'userC' | 'Marked as incompletestatus'

    }

    @Unroll
    def "abort execution authorizing check fail"() {
        given:
            service.scheduledExecutionService = Mock(ScheduledExecutionService)
            service.metricService = Mock(MetricService)
            service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            service.reportService = Mock(ReportService)
            service.notificationService = Mock(NotificationService)
            service.workflowService = Mock(WorkflowService)
            def authorizingExec = Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_KILL)>>{
                    throw new UnauthorizedAccess('kill','execution','blah')
                }
            }
        when:
            def result = service.abortExecution(authorizingExec, null, false)
        then:
            UnauthorizedAccess t = thrown()
    }
    @Unroll
    def "abort execution as user authorizing check fail"() {
        given:
            service.scheduledExecutionService = Mock(ScheduledExecutionService)
            service.metricService = Mock(MetricService)
            service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            service.reportService = Mock(ReportService)
            service.notificationService = Mock(NotificationService)
            service.workflowService = Mock(WorkflowService)
            def authorizingExec = Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_KILL) >> new Execution()
                1 * authorize(RundeckAccess.Execution.APP_KILLAS) >> {
                    throw new UnauthorizedAccess('killAs', 'execution', 'blah')
                }
            }
        when:
            def result = service.abortExecution(authorizingExec, 'user1', false)
        then:
            UnauthorizedAccess t = thrown()
            t.action=='killAs'
    }

    def "get NodeService from Context"() {
        given:

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }
        service.rundeckNodeService = Mock(NodeService){}

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null)
        then:
        val != null
        val.getNodeService() != null

    }

    def "loadSecureOptionStorageDefaultsWithOptionParam"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-env '+env,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec(
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                )
                        ]
                ),
                options: [
                        new Option(
                                name: 'env',
                                required: true
                        ),
                        new Option(
                                name: 'pass',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/${option.env}/pass'
                        )
                ]
        )
        job.save()

        Map secureOptsExposed = [:]
        Map secureOpts = [:]
        def authContext = Mock(AuthContext)
        Map<String, String> args = OptionsParserUtil.parseOptsFromString(job.argString)
        service.storageService = Mock(StorageService)


        when:
        service.loadSecureOptionStorageDefaults(job, secureOptsExposed, secureOpts, authContext,false, args)

        then:
        service.storageService.storageTreeWithContext(authContext) >> Mock(KeyStorageTree) {
            hasPassword('keys/opta/pass')>>{
                return true
            }
            readPassword('keys/opta/pass') >> {
                    return 'pass1'.bytes
            }
            hasPassword('keys/optb/pass')>>{
                return true
            }
            readPassword('keys/optb/pass') >> {
                    return 'pass2'.bytes
            }
            hasPassword('keys/optc/pass')>>{
                return true
            }
            readPassword('keys/optc/pass') >> {
                    return 'pass3'.bytes
            }
            hasPassword(_) >> {
                return true
            }
            readPassword(_) >> {
                return ''.bytes
            }
        }
        expectedpass == secureOpts['pass']
        where:
        expectedpass    | env
        'pass1'         | 'opta'
        'pass2'         | 'optb'
        'pass3'         | 'optc'
        ''              | 'other'

    }

    def "cleanup execution should set custom state"() {
        given:
        Execution e = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false,
                dateStarted: new Date(),
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ).save(),
                ).save(flush: true)

        def spyService = Spy(ExecutionService) {
            // Stub out all internal methods we don't want to execute
            triggerJobCompleteNotifications(_, _) >> { }
            reportExecutionResult(_) >> [:]
            logExecution(_, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _) >> { }
            logExecutionLog4j(_, _, _) >> { }
        }
        spyService.jobStatsDataProvider = Mock(GormJobStatsDataProvider)

        when:
        spyService.cleanupExecution(e, status)

        then:
        e.refresh()
        e.id != null
        e.status == result
        e.cancelled == (status == null)
        // No stats collected for adhoc executions (no scheduledExecution)
        0 * spyService.jobStatsDataProvider.updateJobStats(_, _, _, _, _)

        where:
        status      | result
        'testvalue' | 'testvalue'
        null        | 'false'
    }

    def "updateScheduledExecStatistics should collect stats for failed executions"() {
        given: "a job UUID, execution ID, and execution time"
        def jobUuid = UUID.randomUUID().toString()
        def executionId = 123L
        def executionTime = 5000L
        def dateCompleted = new Date()
        def mockConfigService = Mock(ConfigurationService)
        mockConfigService.getBoolean("executionDailyMetrics.enabled", false) >> true
        service.jobStatsDataProvider = new GormJobStatsDataProvider()
        service.jobStatsDataProvider.configurationService = mockConfigService

        when: "updateScheduledExecStatistics is called with failed status"
        def result = service.updateScheduledExecStatistics(jobUuid, executionId, executionTime, 'failed', dateCompleted)

        then: "stats are collected"
        result == true
        def stats = ScheduledExecutionStats.findByJobUuid(jobUuid)
        stats != null
    }

    def "updateScheduledExecStatistics should collect stats for all status types"() {
        given: "a job UUID and execution details"
        def jobUuid = UUID.randomUUID().toString()
        def dateCompleted = new Date()
        def mockConfigService = Mock(ConfigurationService)
        mockConfigService.getBoolean("executionDailyMetrics.enabled", false) >> true
        service.jobStatsDataProvider = new GormJobStatsDataProvider()
        service.jobStatsDataProvider.configurationService = mockConfigService

        when: "multiple executions with different statuses are tracked"
        service.updateScheduledExecStatistics(jobUuid, 1L, 1000L, 'succeeded', dateCompleted)
        service.updateScheduledExecStatistics(jobUuid, 2L, 2000L, 'failed', dateCompleted)
        service.updateScheduledExecStatistics(jobUuid, 3L, 3000L, 'aborted', dateCompleted)
        service.updateScheduledExecStatistics(jobUuid, 4L, 4000L, 'timedout', dateCompleted)

        then: "all executions are tracked"
        def stats = ScheduledExecutionStats.findByJobUuid(jobUuid)
        stats != null
        def content = stats.getContentMap()
        // Rolling-10 should only count succeeded (our fix)
        content.execCount == 1
        content.totalTime == 1000
    }

    def "get NodeService from origContext only if exists for referenced from another projects jobs"() {
        given:

        def orgProject = 'prgProj'
        def jobProj = 'testproj'

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, orgProject)
            0 * filterNodeSet(null, jobProj)
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }
        service.rundeckNodeService = Mock(NodeService){}

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: jobProj,
                loglevel: 'WARN',
                doNodedispatch: false
        )

        def origContext = Mock(StepExecutionContext){
            getFrameworkProject() >> orgProject
            getStepContext() >> []

        }

        when:
        def val = service.createContext(se, origContext, null, null, null, null, null,
        null, null, null, null, null, null, null, false)
        then:
        val != null
        val.getNodeService() != null

    }

    def "createContext keeps the error handler marker so lifecycle components can read it when the job reference starts"() {
        // The job reference context is what execution lifecycle components receive in
        // beforeJobStarts, so the marker describing a job reference invoked as an error handler must survive it
        given:
        def jobProj = 'testproj'

        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            1 * filterAuthorizedNodes(*_)
        }
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, jobProj)
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }
        service.rundeckNodeService = Mock(NodeService) {}

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: jobProj,
                loglevel: 'WARN',
                doNodedispatch: false
        )

        def origContext = Mock(StepExecutionContext) {
            getFrameworkProject() >> jobProj
            getStepContext() >> []
            getComponentList() >> [
                    ContextComponent.with(
                            "WorkflowItemErrorHandlerContext",
                            WorkflowItemErrorHandlerContext.INSTANCE,
                            WorkflowItemErrorHandlerContext
                    )
            ]
        }

        when:
        def val = service.createContext(se, origContext, null, null, null, null, null,
                                        null, null, null, null, null, null, null, false)

        then:
        val != null
        val.componentForType(WorkflowItemErrorHandlerContext).present
    }

    def "parent job fails if the job ref goes timeout"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                uuid: UUID.randomUUID().toString(),
                jobName: jobname,
                project: project,
                groupPath: group,
                timeout: '3s',
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'sleep 10']
                        )]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
            _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                nodeSet
            }
            authorizeProjectJobAll(*_) >> true
        }
        service.frameworkService = Mock(FrameworkService) {

        }
        service.notificationService = Mock(NotificationService)
        def framework = Mock(Framework)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> framework

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )

        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>false
        }
        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult,interrupt:true]
            }
        }
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def res = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        res instanceof StepExecutionResultImpl
        !res.success


    }

    def "parent job fails if the job ref with enforced allowed values has non allowed values"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        Option opt = new Option(name: 'test1', enforced: true, optionValues: null)
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-test1 b',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'echo A']
                        )]
                ),
                retry: '1'
        )
        job.save()
        job.addToOptions(opt)
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                1 * authorizeProjectJobAll(*_) >> true
            }
        service.frameworkService = Mock(FrameworkService)


        service.notificationService = Mock(NotificationService)
        def executionListener = Mock(ExecutionListener)
        def framework = Mock(Framework)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> framework
            getExecutionListener() >> executionListener

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['-test1', 'Asdd'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )

        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>false
        }
        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult,interrupt:true]
            }
        }
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def res = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,_,_) >> {
            [
                    optionSelect : opt,
                    values       : ["A", "B", "C"],
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }

        1 * executionListener.log(_,_)
        res instanceof StepExecutionResultImpl
        !res.success
        res.failureMessage == "Invalid options: [test1]"


    }

    def "notification invocation on job ref"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    nodeSet
                }
                authorizeProjectJobAll(*_) >> true
            }
        service.frameworkService = Mock(FrameworkService) {

        }

            service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)



        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>success
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        1 * service.notificationService.asyncTriggerJobNotification('start', _, _)
        1 * service.notificationService.asyncTriggerJobNotification(trigger, _, _)
        where:
        success      | trigger
        true         | 'success'
        false        | 'failure'
    }

    def "avgduration notification on job ref uses the job threshold"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                notifyAvgDurationThreshold: threshold
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.jobStatsDataProvider = Mock(GormJobStatsDataProvider) {
            getStatsContent(_) >> Mock(StatsContent) {
                getExecCount() >> 1L
                getTotalTime() >> 1L
            }
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    nodeSet
                }
                authorizeProjectJobAll(*_) >> true
            }
        service.frameworkService = Mock(FrameworkService) {

        }

            service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)



        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                // run longer than the 1ms average
                Thread.sleep(20)
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        avgCount * service.notificationService.asyncTriggerJobNotification('avgduration', _, { Map data ->
            // Historical average (1ms), not the resolved threshold.
            data.averageDuration == 1L
        })
        where:
        threshold   | avgCount
        null        | 1
        '1%'        | 1
        '10m'       | 0
        '+10m'      | 0
        // 60000000% of the 1ms average is 600001ms, so a pause cannot cross it.
        '60000000%' | 0
    }

    def "export variables on job ref are added to output context"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        def sharedContext = SharedDataContextUtils.sharedContext()
        sharedContext.merge(ContextView.global(), DataContextUtils.context("export", [globular: "globalvalue"]))

        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test', argString: '-delay 12'])]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id], data:[testVar: "test"]]
        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
            _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                nodeSet
            }
            authorizeProjectJobAll(*_) >> true
        }
        service.frameworkService = Mock(FrameworkService) {

        }

        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)
            getOutputContext()>>new DataOutput(ContextView.global())

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                ignoreNotifications,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>success
            getSharedContext() >> Mock(WFSharedContext) {
                consolidate()>>sharedContext
            }
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        origContext.getOutputContext().getSharedContext().getData(ContextView.global()) == ["export":[globular: "globalvalue"]]

        where:
        success      | ignoreNotifications
        true         | true
        false        | true
        true         | false
        false        | false
    }

    def "respect disabled execution on job ref"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                executionEnabled: false
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    nodeSet
                }
                authorizeProjectJobAll(*_) >> true
            }
        service.frameworkService = Mock(FrameworkService) {

        }



        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                failOnDisable,
                false,
                null,
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)

        service.metricService = Mock(MetricService)

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def result = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * service.metricService.withTimer(_,_,_)

        result.success == expectedSucces
        where:
        failOnDisable   | expectedSucces
        true            | false
        false           | true
    }

    void "create execution dynamic threadcount from option"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                nodeThreadcountDynamic: "\${option.threadCount}",
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        def opt1 = new Option(name: 'threadCount', enforced: false, required: false, defaultValue: "10")

        assert job.validate()

        job.addToOptions(opt1)
        null != job.save()


        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                [executionType: 'user']
        )

        then:
        e2 != null
        e2.nodeThreadcount == 10

    }

    void "create execution dynamic threadcount from value"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                nodeThreadcountDynamic: "15",
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                [ executionType: 'user']
        )

        then:
        e2 != null
        e2.nodeThreadcount == 15

    }

    void "wrong execution dynamic threadcount from option"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                nodeThreadcountDynamic: "\${option.threadCount}",
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        def opt1 = new Option(name: 'threadCount', enforced: false, required: false, defaultValue: "wrongthreadcountvalue")

        assert job.validate()

        job.addToOptions(opt1)
        null != job.save()


        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                [executionType: 'user']
        )

        then:
        e2 != null
        e2.nodeThreadcount == 1

    }

    def "execut job ref from uuid"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    nodeSet
                }
                authorizeProjectJobAll(*_) >> true
            }
        service.frameworkService = Mock(FrameworkService) {
        }
            def executionListener = Mock(ExecutionListener)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)
            getExecutionListener() >> executionListener

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                null,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                null,
            null,
                false,
                'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                false,
                false,
                false
                )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def ret = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * executionListener.log(_)
        ret.success
    }


    def "disable stats for job ref execution by framework property"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {
            getFrameworkProperties() >> (['rundeck.disable.ref.stats': propValue] as Properties)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor) {
                _ * filterAuthorizedNodes(_, _, _, _) >> { args ->
                    nodeSet
                }
                authorizeProjectJobAll(*_) >> true
            }

            def executionListener = Mock(ExecutionListener)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)
            getExecutionListener() >> executionListener

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                null,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def ret = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        def refexec = ReferencedExecution.findByJobUuid(job.uuid)
        def seStats = ScheduledExecutionStats.findByJobUuid(job.uuid)
        if(expectedRef){
            seStats.getContentMap().refExecCount==0
        }else{
            seStats.getContentMap().refExecCount==1
        }
        0 * executionListener.log(_)
        ret.success
        where:
        propValue | expectedRef
        'true'    | false
        'false'   | true
        ''        | true
    }
    def "createJobReferenceContext import options"() {
        given:
        def context = ExecutionContextImpl.builder().
            threadCount(1).
            keepgoing(false).
            dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']]).
            privateDataContext(['option': [:],]).
            user('aUser').
            build()
        ScheduledExecution se = new ScheduledExecution(
            jobName: 'blue',
            project: 'AProject',
            groupPath: 'some/where',
            description: 'a job',
            workflow: new Workflow(
                keepgoing: true,
                commands: [new CommandExec(
                    [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                )]
            ),
            )
        null != se
        def opt1 = new Option(name: 'monkey', enforced: false, required: false)
        def opt2 = new Option(name: 'delay', enforced: false, required: false)
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        null != se.save()

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
            se,
            null,
            context,
            ['-test3', 'fix'] as String[],
            null, null, null, null, null, null, false,
            importOptions,
            true, false
        )

        then:
        newCtxt.dataContext.option
        expectedSize == newCtxt.dataContext.option.size()

        where:
        importOptions | expectedSize
        true          | 2
        false         | 1
    }


    def "loadSecureOptionStorageDefaults replace job vars"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec(
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                )
                        ]
                ),
                options: [
                        new Option(
                                name: 'pass',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: 'keys/${job.username}/pass'
                        )
                ]
        )
        job.save()

        Map secureOptsExposed = [:]
        Map secureOpts = [:]
        def authContext = Mock(AuthContext)
        Map<String, String> args = OptionsParserUtil.parseOptsFromString(job.argString)
        service.storageService = Mock(StorageService)

        def jobcontext = [:]
        jobcontext.id = job.extid
        jobcontext.name = job.jobName
        jobcontext.group = job.groupPath
        jobcontext.project = job.project
        jobcontext.username = username
        jobcontext['user.name'] = jobcontext.username


        when:
        service.loadSecureOptionStorageDefaults(job, secureOptsExposed, secureOpts, authContext,false,
                args,jobcontext)

        then:
        service.storageService.storageTreeWithContext(authContext) >> Mock(KeyStorageTree) {
            hasPassword('keys/admin/pass') >> true
            readPassword('keys/admin/pass') >> {
                return 'pass1'.bytes
            }
            hasPassword('keys/dev/pass') >> true
            readPassword('keys/dev/pass') >> {
                return 'pass2'.bytes
            }
            hasPassword('keys/op/pass') >> true
            readPassword('keys/op/pass') >> {
                return 'pass3'.bytes
            }
            hasPassword(_) >> {
                return true
            }
            readPassword(_) >> {
                return ''.bytes
            }
        }
        expectedpass == secureOpts['pass']
        where:
        expectedpass    | username
        'pass1'         | 'admin'
        'pass2'         | 'dev'
        'pass3'         | 'op'
        ''              | 'user'

    }


    def "loadSecureOptionStorageDefaults node deferred variables"() {
        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec(
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                )
                        ]
                ),
                options: [
                        new Option(
                                name: 'pass',
                                secureInput: true,
                                secureExposed: false,
                                defaultStoragePath: securepath
                        )
                ]
        )
        job.save()

        Map secureOptsExposed = [:]
        Map secureOpts = [:]
        def authContext = Mock(AuthContext)
        Map<String, String> args = OptionsParserUtil.parseOptsFromString(job.argString)
        service.storageService = Mock(StorageService)

        def jobcontext = [:]
        jobcontext.id = job.extid
        jobcontext.name = job.jobName
        jobcontext.group = job.groupPath
        jobcontext.project = job.project
        jobcontext.username = 'admin'
        jobcontext['user.name'] = jobcontext.username

        def secureOptionNodeDeferred = [:]


        when:
        service.loadSecureOptionStorageDefaults(job, secureOptsExposed, secureOpts, authContext,false,
                args,jobcontext,secureOptionNodeDeferred)

        then:
        secureOptionNodeDeferred
        secureOptionNodeDeferred.size()==1
        secureOptionNodeDeferred['pass']
        secureOptionNodeDeferred['pass']==securepath

        where:
        securepath                         | _
        'keys/${node.hostname}/pass'       | _
        'keys/${node.username}/pass'       | _

    }

    def "createJobReferenceContext file type option"() {
        given:
        def context = ExecutionContextImpl.builder().
                threadCount(1).
                keepgoing(false).
                dataContext(['option': ['monkey': 'wakeful', 'file':'0000000'], 'secureOption': [:], 'job': ['execid': '123']]).
                privateDataContext(['option': [:],]).
                user('aUser').
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        def opt1 = new Option(name: 'monkey', enforced: false, required: false)
        def opt2 = new Option(name: 'delay', enforced: false, required: false)
        def opt3 = new Option(name: 'file', required: true, enforced: false, optionType: 'file')
        assert opt3.validate()
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        se.addToOptions(opt3)
        null != se.save()

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }

        service.fileUploadService = Mock(FileUploadService) {
            1 * validateFileRefForJobOption(_, _, _, _) >> [
                    valid: true
            ]
            1 * executionBeforeStart(_,true)
        }
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                ['-test3', 'fix'] as String[],
                null, null, null, null, null, null, false,
                importOptions,
                true, false
        )

        then:
        newCtxt.dataContext.option
        expectedSize == newCtxt.dataContext.option.size()

        where:
        importOptions | expectedSize
        true          | 3
    }

    def "createJobReferenceContext default values"() {
        given:
        def context = ExecutionContextImpl.builder()
                                          .
                threadCount(1)
                                          .
                keepgoing(false)
                                          .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                                          .
                privateDataContext(['option': [:],])
                                          .
                user('aUser')
                                          .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                )
        null != se
        def opt1 = new Option(name: 'test1', enforced: false, required: false, defaultValue: "test123.")
        assert opt1.validate()
        se.addToOptions(opt1)
        null != se.save()

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                [] as String[],
                null, null, null, null, null, null, false, false, true, false
        )

        then:
        newCtxt.dataContext['option'] == ['test1': 'test123.']
    }

    def "createJobReferenceContext default multi-values"() {
        given:
        def context = ExecutionContextImpl.builder()
                                          .
                threadCount(1)
                                          .
                keepgoing(false)
                                          .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                                          .
                privateDataContext(['option': [:],])
                                          .
                user('aUser')
                                          .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                )
        null != se
        def opt1 = new Option(name: 'test1', multivalued: true, delimiter: "," , enforced: false, required: false, defaultValue: "A,B")
        assert opt1.validate()
        se.addToOptions(opt1)
        null != se.save()

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                [] as String[],
                null, null, null, null, null, null, false, false, true,false
        )

        then:
        newCtxt.dataContext['option'] == ['test1.delimiter':',', 'test1':'A,B']

    }


    def "execut job ref empty node filter successOnEmptyNodeFilter false"(){
        given:
        def jobname = 'refjobx'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'x job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                successOnEmptyNodeFilter: false

        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    new NodeSetImpl()
                }
            }

            def executionListener = Mock(ExecutionListener)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> new NodeSetImpl()
            getFramework() >> Mock(Framework)
            getExecutionListener() >> executionListener

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                null,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                false,
                'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def ret = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        thrown StepException
    }

    def "execut job ref empty node filter successOnEmptyNodeFilter true"(){
        given:
        def jobname = 'refjobx'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'x job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                successOnEmptyNodeFilter: true

        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    new NodeSetImpl()
                }
            }

            def executionListener = Mock(ExecutionListener)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> new NodeSetImpl()
            getFramework() >> Mock(Framework)
            getExecutionListener() >> executionListener

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                null,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                false,
                'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def ret = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * executionListener.log(_)
        ret.success
    }

    def "createJobReferenceContext default values secure option"() {
        given:
            def context = ExecutionContextImpl.builder()
                                              .
                threadCount(1)
                                              .
                keepgoing(false)
                                              .
                dataContext(['option': ['monkey': 'wakeful'], 'secureOption': [:], 'job': ['execid': '123']])
                                              .
                privateDataContext(['option': [:],])
                                              .
                user('aUser')
                                              .
                build()
            ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                    keepgoing: true,
                    commands: [new CommandExec(
                        [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                    )]
                ),
                options: [
                        new Option(
                                name: 'pass',
                                secureInput: true,
                                secureExposed: true,
                                defaultStoragePath: "keys/admin/pass"
                        )
                ]
                )
        null != se
        null != se.save()
        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)>>{
                    new NodeSetImpl()
                }
            }

        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.storageService = Mock(StorageService)
        def authContext = Mock(AuthContext)
        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                [] as String[],
                null, null, null, null, null, null, false, false, false, false
        )

        then:

        2*service.storageService.storageTreeWithContext(_) >> Mock(KeyStorageTree) {
            hasPassword('keys/admin/pass')>>true
            readPassword('keys/admin/pass') >> {
                return 'pass1'.bytes
            }
        }

        newCtxt.dataContext['secureOption'] == ['pass': 'pass1']
    }

    def "createJobReferenceContext secure opts default storage path resolve reference"() {
        given:
        def context = ExecutionContextImpl.builder()
                .
                threadCount(1)
                .
                keepgoing(false)
                .
                dataContext(['option': ['optionparent': 'pass'], 'secureOption': [:], 'job': ['execid': '123']])
                .
                privateDataContext(['option': [:],])
                .
                user('aUser')
                .
                build()
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
        )
        null != se
        def opt1 = new Option(
                name: 'optionchild',
                enforced: false,
                required: true,
                secureInput: false,
                default: 'passchild'
        )
        def opt2 = new Option(
                name: 'password',
                enforced: false,
                required: false,
                secureInput: true,
                secureExposed: true,
                defaultStoragePath: 'keys/${option.optionchild}/myPassword'
        )
        assert opt1.validate()
        assert opt2.validate()
        se.addToOptions(opt1)
        se.addToOptions(opt2)
        null != se.save()

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'AProject')
            1 * getProjectGlobals(*_)
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                1 * filterAuthorizedNodes(*_)>>{
                    new NodeSetImpl()
                }
            }

        service.fileUploadService = Mock(FileUploadService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.storageService = Mock(StorageService)

        when:

        def newCtxt = service.createJobReferenceContext(
                se,
                null,
                context,
                ['-optionchild', 'pass'] as String[],//null values for the input options
                null, null, null, null, null, null, false, false, true, false
        )

        then:
        newCtxt.dataContext['secureOption'] == ['password': 'newtest1']
        newCtxt.dataContext['option'] == ['optionchild': 'pass', 'password':'newtest1']

        service.storageService.storageTreeWithContext(_) >> Mock(KeyStorageTree) {
            1 * hasPassword('keys/pass/myPassword') >> true
            1 * readPassword('keys/pass/myPassword') >> {
                return 'newtest1'.bytes
            }
        }
    }

    def "notification invocation on job ref pass ScheduledExecution directly"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)



        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>success
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        1 * service.notificationService.asyncTriggerJobNotification('start', job.uuid, _)
        1 * service.notificationService.asyncTriggerJobNotification(trigger, job.uuid, _)
        where:
        success      | trigger
        true         | 'success'
        false        | 'failure'
    }

    void "create execution exclude filter"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                doNodedispatch: true,
                filter:'tags: running',
                filterExclude:'name: nodea',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['extra.option.test': '12', executionType: 'user']
        )

        then:
        e2 != null
        e2.filterExclude == 'name: nodea'
    }


    def "Create execution context with exclude filter"() {
        given:

        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: true,
                filter:'tags: running',
                filterExclude:'name: nodea'
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null)
        then:
        val != null
        val.nodeSelector != null
        val.nodeSelector.acceptNode(new NodeEntryImpl(nodename: 'nodeb', tags: ['running'] as Set))
        !val.nodeSelector.acceptNode(new NodeEntryImpl(nodename: 'nodea', tags: ['running'] as Set))
        val.frameworkProject == "testproj"
    }

    /**
     * Issue #9895: the exclude filter must remove nodes independently of the exclusions in the node filter,
     * as scheduled executions rely on the filters alone to select nodes.
     */
    def "Create execution context applies exclude filter independently of node filter exclusions"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: true,
                executionType: 'scheduled',
                filter: 'tags: qa+businessunit+system !tags: db,lab2',
                filterExclude: 'hostname: testhost1.domain.com,testhost2.domain.com'
        )
        def nodes = new NodeSetImpl()
        nodes.putNode(new NodeEntryImpl(nodename: 'app1', hostname: 'app1.domain.com', tags: ['qa', 'businessunit', 'system'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'db1', hostname: 'db1.domain.com', tags: ['qa', 'businessunit', 'system', 'db'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'test1', hostname: 'testhost1.domain.com', tags: ['qa', 'businessunit', 'system'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'other1', hostname: 'other1.domain.com', tags: ['prod'] as Set))

        when:
        def val = service.createContext(se, null, null, null, null, null, null)

        then:
        NodeFilter.filterNodes(val.nodeSelector, nodes).nodeNames as Set == ['app1'] as Set
    }

    /**
     * Issue #9895: exclusions in the node filter and the exclude filter are both applied
     */
    def "filtersAsNodeSet applies exclude filter independently of node filter exclusions"() {
        given:
        def nodes = new NodeSetImpl()
        nodes.putNode(new NodeEntryImpl(nodename: 'app1', hostname: 'app1.domain.com', tags: ['web'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'db1', hostname: 'db1.domain.com', tags: ['web', 'db'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'test1', hostname: 'testhost1.domain.com', tags: ['web'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'legacy1', hostname: 'legacy1.domain.com', tags: ['web', 'legacy'] as Set))
        nodes.putNode(new NodeEntryImpl(nodename: 'other1', hostname: 'other1.domain.com', tags: ['prod'] as Set))

        when:
        def nodeset = ExecutionService.filtersAsNodeSet(
                [filter: filter, filterExclude: filterExclude, nodeExcludePrecedence: true]
        )

        then:
        NodeFilter.filterNodes(nodeset, nodes).nodeNames as Set == expected as Set

        where:
        filter                 | filterExclude                       | expected
        'tags: web'            | null                                | ['app1', 'db1', 'test1', 'legacy1']
        'tags: web !tags: db'  | null                                | ['app1', 'test1', 'legacy1']
        'tags: web'            | 'hostname: testhost1.domain.com'    | ['app1', 'db1', 'legacy1']
        'tags: web !tags: db'  | 'hostname: testhost1.domain.com'    | ['app1', 'legacy1']
        'tags: web !tags: db'  | 'tags: legacy'                      | ['app1', 'test1']
        'tags: web'            | 'tags: web !name: app1'             | ['app1']
        null                   | 'tags: web'                         | ['other1']
    }

    def "get Global Plugin Configurations"() {

        given:
        def project = "asdf"
        service.frameworkService = Stub(FrameworkService) {
            // framework.globalfilter.* comes from framework.properties (via getFrameworkPropertiesMap)
            getFrameworkPropertiesMap() >> frameworkProps
            // project.globalfilter.* comes from project properties
            getProjectProperties(project) >> projectProps
        }
        when:

        def result = service.getGlobalPluginConfigurations(project)
        then:

        result.size() == expectedSize
        // Validate plugin properties
        if (expectedSize > 0) {
            result.eachWithIndex { plugin, idx ->
                assert plugin.service == ServiceNameConstants.LogFilter
                assert plugin.provider == expectedProviders[idx]
                assert plugin.configuration == expectedConfigs[idx]
            }
        }

        where:
        expectedSize | frameworkProps | projectProps | expectedProviders | expectedConfigs
        // Only framework global filter
        1            | ['framework.globalfilter.1.type':'mask-passwords',
                        'framework.globalfilter.1.config.replacement':'[SECURE]',
                        'framework.globalfilter.1.config.color': 'blue'] | [:] |
                      ['mask-passwords'] |
                      [['replacement':'[SECURE]', 'color':'blue']]
        // Only project global filter
        1            | [:] | ['project.globalfilter.1.type':'highlight-output',
                              'project.globalfilter.1.config.regex':'test',
                              'project.globalfilter.1.config.bgcolor': 'yellow'] |
                      ['highlight-output'] |
                      [['regex':'test', 'bgcolor':'yellow']]
        // No filters
        0            | [:] | [:] | [] | []
        // Both framework and project filters (project filters come first)
        2            | ['framework.globalfilter.1.type':'mask-passwords',
                        'framework.globalfilter.1.config.replacement':'[SECURE]',
                        'framework.globalfilter.1.config.color': 'blue'] |
                      ['project.globalfilter.1.type':'highlight-output',
                       'project.globalfilter.1.config.regex':'test',
                       'project.globalfilter.1.config.bgcolor': 'yellow'] |
                      ['highlight-output', 'mask-passwords'] |
                      [['regex':'test', 'bgcolor':'yellow'], ['replacement':'[SECURE]', 'color':'blue']]
        // Multiple framework filters
        2            | ['framework.globalfilter.1.type':'mask-passwords',
                        'framework.globalfilter.1.config.replacement':'[SECURE]',
                        'framework.globalfilter.1.config.color': 'blue',
                        'framework.globalfilter.2.type':'highlight-output',
                        'framework.globalfilter.2.config.regex':'test',
                        'framework.globalfilter.2.config.bgcolor': 'yellow'] | [:] |
                      ['mask-passwords', 'highlight-output'] |
                      [['replacement':'[SECURE]', 'color':'blue'], ['regex':'test', 'bgcolor':'yellow']]

    }

    void "runnow execution with exclude filter"() {

        given:
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                description: 'a job',
                doNodedispatch: true,
                filter:'tags: running',
                filterExclude:'name: nodea',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                )
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['_replaceNodeFilters': 'true', 'nodeIncludeName':'SelectedNode', executionType: 'user','nodeoverride':'cherrypick']
        )

        then:
        e2 != null
        e2.filter == "name: SelectedNode"
        e2.filterExclude == null
    }

    def "skip notification property on job ref"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }
            service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)


        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                true,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>success
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * service.notificationService.asyncTriggerJobNotification('start', _, _)
        0 * service.notificationService.asyncTriggerJobNotification(trigger, _, _)
        where:
        success      | trigger
        true         | 'success'
        false        | 'failure'
    }

    def "parent job fails if the job ref goes timeout using option variable"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                timeout: '${option.timeout}',
                description: 'a job',
                argString: '-args b -timeout 3s',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'sleep 10']
                        )]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }
            service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)

        service.notificationService = Mock(NotificationService)
        def framework = Mock(Framework)

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> framework

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'timeout'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )

        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>false
        }
        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult,interrupt:true]
            }
        }
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def res = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        1 * service.executionUtilService.runRefJobWithTimer(_, _, _, 3000)
        res instanceof StepExecutionResultImpl
        !res.success
    }

    def "Create execution context with global vars and option value replacement"() {
        given:

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [a: 'b', c: 'd']
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }
            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }

        Execution se = new Execution(
                argString: "-test \${globals.a}",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null)
        then:
        val != null
        val.dataContext.option.test == 'b'
        val.nodeSelector == null
        val.frameworkProject == "testproj"
        "testuser" == val.user
        1 == val.loglevel
        !val.executionListener
        val.dataContext.globals == [a: 'b', c: 'd']
    }

    def "Create execution context with global vars and option value replacement not found"() {
        given:

        service.frameworkService = Mock(FrameworkService) {
            1 * filterNodeSet(null, 'testproj')
            1 * getProjectGlobals(*_) >> [a: 'b', c: 'd']
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }

        Execution se = new Execution(
                argString: "-test \${globals.test}",
                user: "testuser",
                project: "testproj",
                loglevel: 'WARN',
                doNodedispatch: false
        )

        when:
        def val = service.createContext(se, null, null, null, null, null, null)
        then:
        val != null
        val.dataContext.option.test == '\${globals.test}'
        val.nodeSelector == null
        val.frameworkProject == "testproj"
        "testuser" == val.user
        1 == val.loglevel
        !val.executionListener
        val.dataContext.globals == [a: 'b', c: 'd']
    }

    def "execute job with secure remote option changed by job life cycle" () {
        given:
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService){
            beforeJobExecution(_,_) >> Mock(JobLifecycleStatus){
                1 * isUseNewValues() >> true
                2 * getOptionsValues() >> ["securedOption1" : "secured option changed value"]
            }
        }

        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }

        def securedOpts = ["securedOption1" : "secured option original value"]
        def securedExposedOpts = ["securedExposedOption1" : "secured exposed option original value"]
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['extra.option.test': '12', executionType: 'user'],
                false,
                -1,
                securedOpts,
                securedExposedOpts
        )

        then:
        e2 != null
        securedOpts.get("securedOption1") == "secured option changed value"
        securedOpts.size() == 1
        securedExposedOpts.get("securedExposedOption1") == "secured exposed option original value"
        securedExposedOpts.size() == 1
        e2.user == 'testuser'
    }

    def "execute job with secure exposed option changed by job life cycle" () {
        given:
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService){
            beforeJobExecution(_,_) >> Mock(JobLifecycleStatus){
                1 * isUseNewValues() >> true
                2 * getOptionsValues() >> ["securedExposedOption1" : "secured exposed option changed value"]
            }
        }

        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }

        def securedOpts = ["securedOption1" : "secured option original value"]
        def securedExposedOpts = ["securedExposedOption1" : "secured exposed option original value"]
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['extra.option.test': '12', executionType: 'user'],
                false,
                -1,
                securedOpts,
                securedExposedOpts
        )

        then:
        e2 != null
        securedOpts.get("securedOption1") == "secured option original value"
        securedOpts.size() == 1
        securedExposedOpts.get("securedExposedOption1") == "secured exposed option changed value"
        securedExposedOpts.size() == 1
        e2.user == 'testuser'
    }


    def "execute job with secure remote and exposed options changed by job life cycle" () {
        given:
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService){
            beforeJobExecution(_,_) >> Mock(JobLifecycleStatus){
                1 * isUseNewValues() >> true
                2 * getOptionsValues() >> ["securedExposedOption1" : "secured exposed option changed value",
                                           "securedOption1" : "secured option changed value"]
            }
        }

        ScheduledExecution job = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()

        service.frameworkService = Stub(FrameworkService) {
            getServerUUID() >> null
        }
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'user1'
        }
        service.scheduledExecutionService = Mock(ScheduledExecutionService){
            getNodes(_,_) >> null
        }

        def securedOpts = ["securedOption1" : "secured option original value"]
        def securedExposedOpts = ["securedExposedOption1" : "secured exposed option original value"]
        when:
        Execution e2 = service.createExecution(
                job,
                authContext,
                'testuser',
                ['extra.option.test': '12', executionType: 'user'],
                false,
                -1,
                securedOpts,
                securedExposedOpts
        )

        then:
        e2 != null
        securedOpts.get("securedOption1") == "secured option changed value"
        securedOpts.size() == 1
        securedExposedOpts.get("securedExposedOption1") == "secured exposed option changed value"
        securedExposedOpts.size() == 1
        e2.user == 'testuser'
    }

    def "can read storage password using variables"() {
        given:
        AuthContext context = Mock(AuthContext)
        service.storageService = Mock(StorageService)

        when:
        def result = service.canReadStoragePassword(context, path, false)

        then:
        service.storageService.storageTreeWithContext(context) >> Mock(KeyStorageTree) {
            0 * hasPassword(path)
        }
        result == canread

        where:
        path                            | canread
        'keys/${job.username}/password' | true

    }



    def "abort run on aborted execution"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                abortedby: 'admin'
        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }
            service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)


        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                group+'/'+jobname,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                project,
                false,
                false,
                null,
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>success
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                closure()
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * service.notificationService.asyncTriggerJobNotification('start', _, _)
        1 * service.notificationService.asyncTriggerJobNotification(trigger, _, _)
        where:
        success      | trigger
        true         | 'success'
        false        | 'failure'
    }

    def "use option vars on remoteurl validation"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: 'test1', enforced: true, optionValues: null)
        se.addToOptions(opt)
        service.scheduledExecutionService = Mock(ScheduledExecutionService)
        when:

        service.validateOptionValues(se, opts)

        then:
        1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,
                ['option':'test1', 'extra':['option':['test1':'Foo']]],_,_) >> {
            [
                    optionSelect : opt,
                    values       : remoteValues,
                    srcUrl       : "cleanUrl",
                    err          : null
            ]
        }

        noExceptionThrown()


        where:
        opts                                           | remoteValues
        ['test1': 'Foo']                               | ["Foo", "Bar"]
    }

    def "get effective node succedeed list"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                abortedby: 'admin',
                workflow: job.workflow
        )
        e1.scheduledExecution = job
        // flush, or the write stays in this session and the new transaction that
        // saveExecutionState opens cannot see it: Execution.get() there returns null.
        e1.save(flush: true) != null

        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        def node2 = new NodeEntryImpl('node2')
        def node3 = new NodeEntryImpl('node3')

        nodeSet.putNode(node1)
        nodeSet.putNode(node2)
        nodeSet.putNode(node3)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {

        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }

        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)
        service.workflowService = Mock(WorkflowService)
        service.notificationService = Mock(NotificationService)
        service.reportService = Mock(ReportService){
            reportExecutionResult(_) >> [:]
        }

        HashSet<String> nodeNames = new HashSet<>(nodeSet.getNodeNames());
        HashMap<String, NodeStepResult> failures = new HashMap<>();
        NodeRecorder recorder = new NodeRecorder()
        recorder.matchedNodes(nodeNames)

        NodeStepResult result = Mock(NodeStepResult)

        failureList.split(",").each {failedNode->
            failures.put(failedNode, result)
        }

        recorder.nodesFailed(failures)

        ExecutionService.AsyncStarted execmap = new ExecutionService.AsyncStarted(
                noderecorder      : recorder,
                execution         : e1,
                scheduledExecution: job
        )

        Map<String, Object> failedNodes = recorder.getFailedNodes()
        Set<String> succeededNodes = recorder.getSuccessfulNodes()

        Map resultMap = [
                status        : success? ExecutionState.succeeded.toString():ExecutionState.failed.toString(),
                dateCompleted : new Date(),
                cancelled     : false,
                timedOut      : false,
                failedNodes   : failedNodes?.keySet(),
                failedNodesMap: failedNodes,
                succeededNodes: succeededNodes,
        ]
        
        // notification trigger is based on execution status but is slightly different.
        def notificationTrigger = success ? 'success' : 'failure'

        when:
        service.saveExecutionState(job.uuid, e1.id, resultMap, execmap, [:])
        // saveExecutionState commits in a transaction of its own. This session is still holding
        // the instance from before that write -- Execution.get() hands back that same cached
        // object -- so re-read it, or the assertions below see what this spec set up.
        e1.refresh()
        then:

        calls * service.workflowService.requestStateSummary(_,succeededNodes.toList()) >> new WorkflowStateFileLoader(workflowState: [nodeSummaries: nodeSummaries])
        1 * service.notificationService.asyncTriggerJobNotification(notificationTrigger, job.uuid, _)

        e1.succeededNodeList == effectiveSuccessNodeList?.join(",")

        where:
        failureList             | calls | nodeSummaries                                                                         |  effectiveSuccessNodeList      | success
        "node2"                 | 1     | [node1: [summaryState:'SUCCEEDED'], node3: [summaryState:'PENDING']]                  |  ["node1"]                     | false
        "node2,node3"           | 1     | [node1: [summaryState:'SUCCEEDED']]                                                   |  ["node1"]                     | false
        "node1,node2,node3"     | 0     | []                                                                                    |  null                          | false
        ""                      | 1     | [node1: [summaryState:'SUCCEEDED'], node2: [summaryState:'SUCCEEDED'], node3: [summaryState:'SUCCEEDED']]   | ["node2","node3","node1"] | true
    }

    def "saveExecutionState records dimensional metrics with the final persisted execution state"() {
        given:
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'abc',
                project: project,
                groupPath: 'path',
                description: 'a job',
                argString: '-args b',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ),
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea01'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                workflow: job.workflow
        )
        e1.scheduledExecution = job
        // flush, or the write stays in this session and the new transaction that
        // saveExecutionState opens cannot see it: Execution.get() there returns null.
        e1.save(flush: true) != null

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)
        service.workflowService = Mock(WorkflowService)
        service.notificationService = Mock(NotificationService)
        service.reportService = Mock(ReportService) {
            reportExecutionResult(_) >> [:]
        }
        service.micrometerExecutionMetricsService = Mock(MicrometerExecutionMetricsService)

        def dateCompleted = new Date()
        Map resultMap = [
                status       : ExecutionState.succeeded.toString(),
                dateCompleted: dateCompleted,
                cancelled    : false,
                timedOut     : false,
        ]
        ExecutionService.AsyncStarted execmap = new ExecutionService.AsyncStarted(
                execution         : e1,
                scheduledExecution: job
        )

        when:
        service.saveExecutionState(job.uuid, e1.id, resultMap, execmap, [:])

        then:
        // must fire with the freshly-saved Execution.get(exId) instance, which carries the real
        // final state -- not execmap.execution, whose dateCompleted/status are never mutated.
        1 * service.micrometerExecutionMetricsService.recordExecution({ Execution saved ->
            saved.id == e1.id &&
            saved.getExecutionState() == ExecutionState.succeeded.toString() &&
            saved.dateCompleted == dateCompleted
        })
    }

    def "saveExecutionState includes the step_node_seconds total on the completion event"() {
        given:
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: 'abc',
                project: project,
                groupPath: 'path',
                description: 'a job',
                argString: '-args b',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                ),
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea02'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                workflow: job.workflow
        )
        e1.scheduledExecution = job
        // flush, or the write stays in this session and the new transaction that
        // saveExecutionState opens cannot see it: Execution.get() there returns null.
        e1.save(flush: true) != null

        // simulate what StepNodeUsageWorkflowListener would have already done during the
        // real execution: accumulate a total and finalize it into the store under this
        // execution's id, before saveExecutionState ever runs.
        def listener = new StepNodeUsageWorkflowListener(e1.id)
        def item = Mock(StepExecutionItem)
        listener.beginStepExecution(Mock(StepExecutor), Mock(StepExecutionContext), item)
        listener.finishStepExecution(Mock(StepExecutor), Mock(StatusResult), Mock(StepExecutionContext), item)
        listener.finishWorkflowExecution(Mock(WorkflowExecutionResult), Mock(StepExecutionContext), null)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService)
        service.workflowService = Mock(WorkflowService)
        service.notificationService = Mock(NotificationService)
        service.reportService = Mock(ReportService) {
            reportExecutionResult(_) >> [:]
        }
        service.micrometerExecutionMetricsService = Mock(MicrometerExecutionMetricsService)

        def capturedEvent = null
        service.metaClass.notify = { String name, Object evt -> capturedEvent = evt }
        Long recordedStepNodeSeconds = null
        service.micrometerExecutionMetricsService.recordStepNodeSeconds(_, _) >> { Execution e, Long sns -> recordedStepNodeSeconds = sns }

        Map resultMap = [
                status       : ExecutionState.succeeded.toString(),
                dateCompleted: new Date(),
                cancelled    : false,
                timedOut     : false,
        ]
        ExecutionService.AsyncStarted execmap = new ExecutionService.AsyncStarted(
                execution         : e1,
                scheduledExecution: job
        )

        when:
        service.saveExecutionState(job.uuid, e1.id, resultMap, execmap, [:])

        then:
        capturedEvent instanceof ExecutionCompleteEvent
        capturedEvent.stepNodeUsageBreakdown != null

        and: "the metric is recorded with the value derived from the event's own breakdown"
        recordedStepNodeSeconds == Math.round(capturedEvent.stepNodeUsageBreakdown.values().sum { it.nanos } / 1_000_000_000.0)

        and: "the store's read-and-remove semantics mean a second lookup for the same execution finds nothing left"
        StepNodeUsageStore.getInstance().takeFinishedBreakdown(e1.id) == null
    }

    def "opt enforced allowed values from Remote Url with sending the username"() {
        given:
        ScheduledExecution se = new ScheduledExecution()
        Option opt = new Option(name: null, enforced: true, defaultValue: null, optionValues: null)
        se.addToOptions(opt)

        UserAndRolesAuthContext admin = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'Admin'
            getRoles() >> new HashSet<String>(['Admin'])
        }

        service.scheduledExecutionService = Mock(ScheduledExecutionService)

        when:
        HashMap optparams = service.parseJobOptionInput([:], se, admin)

        then:
            1 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_,'Admin',_) >> [:]
            0 * service.scheduledExecutionService.loadOptionsRemoteValues(_,_, null,_) >> [:]
    }


    def "validate permission on job from another project"(){
        given:
        def jobname = 'abc'
        def group = 'path'
        def project = 'AProject'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a job',
                argString: '-args b -args2 d',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'test buddy', argString: '-delay 12 -monkey cheese -particle']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d431-b70a-42ad-8ea8-37ad4885ea0d'
        )
        job.save()
        Execution e1 = new Execution(
                project: project,
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        def datacontext = [job:[execid:e1.id]]


        def nodeSet = new NodeSetImpl()
        def node1 = new NodeEntryImpl('node1')
        nodeSet.putNode(node1)

        def refAuth = Mock(SubjectAuthContext)

        service.fileUploadService = Mock(FileUploadService)
        service.executionUtilService = Mock(ExecutionUtilService)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.frameworkService = Mock(FrameworkService) {
            }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * getAuthContextForUserAndRolesAndProject(_,_,project)>>refAuth
                authorizeProjectJobAll(refAuth, _, [AuthConstants.ACTION_RUN], project) >> true
                _ * filterAuthorizedNodes(*_)>>{
                    nodeSet
                }
            }


        def executionListener = Mock(ExecutionListener)
        def userAndRolesAuthContext = Mock(SubjectAuthContext){
            getUsername()>> 'username'
            getRoles()>>['rol']
        }

        def origContext = Mock(StepExecutionContext){
            getDataContext()>>datacontext
            getStepNumber()>>1
            getStepContext()>>[]
            getNodes()>> nodeSet
            getFramework() >> Mock(Framework)
            getExecutionListener() >> executionListener
            getUserAndRolesAuthContext() >> userAndRolesAuthContext

        }
        JobRefCommand item = ExecutionItemFactory.createJobRef(
                null,
                ['args', 'args2'] as String[],
                false,
                null,
                true,
                '.*',
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                'bd80d431-b70a-42ad-8ea8-37ad4885ea0d',
                false,
                false,
                false
        )


        service.notificationService = Mock(NotificationService)
        def dispatcherResult = Mock(DispatcherResult)
        def wresult = Mock(WorkflowExecutionResult){
            isSuccess()>>true
        }


        service.metricService = Mock(MetricService){
            withTimer(_,_,_)>>{classname, name,  closure ->
                [result:wresult]
            }
        }

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }
        when:
        def ret = service.runJobRefExecutionItem(origContext,item,createFailure,createSuccess)
        then:
        0 * executionListener.log(_)
        ret.success
    }

    def "create missed execution"() {
        given:
        Date scheduledTime = new Date(Instant.now().minus(Duration.of(10, ChronoUnit.SECONDS)).toEpochMilli());
        def jobname = 'scheduled job'
        def group = 'scheduled'
        def project = 'proj'
        ScheduledExecution job = new ScheduledExecution(
                jobName: jobname,
                project: project,
                groupPath: group,
                description: 'a scheduled job',
                user: 'user',
                userRoleList: 'role1,role2',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec(
                                [adhocRemoteString: 'echo hello']
                        )]
                ),
                retry: '1',
                uuid: 'bd80d444-0700-42ad-8ea8-37ad4885ea0d'
        )
        if(notification) {
            job.addToNotifications(notification)
            def authContext = Mock(UserAndRolesAuthContext)
            service.frameworkService = Mock(FrameworkService)
            service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
                getAuthContextForUserAndRolesAndProject(_,_,_)>>authContext
            }
            service.storageService = Mock(StorageService) {
                storageTreeWithContext(_)>>Mock(KeyStorageTree)
            }
        }
        job.save()
        service.notificationService = Mock(NotificationService)
        def previousFactory = Promises.promiseFactory
        Promises.promiseFactory = new SynchronousPromiseFactory()
        when:
        service.createMissedExecution(job,"201365e7-2222-433d-a4d9-0d7712df0f84",scheduledTime)
        Execution execution = Execution.findByScheduledExecution(job)
        ExecReport execReport = ExecReport.findByJobUuid(job.uuid.toString())

        then:
        0 * service.notificationService.triggerJobNotification(_,_,_)
        triggerNotificationCalled * service.notificationService.asyncTriggerJobNotification('failure', job.uuid, { it.execution != null })
        execution.project == project
        execution.user == job.user
        execution.userRoleList == job.userRoleList
        execution.dateStarted == scheduledTime
        execution.dateCompleted > execution.dateStarted
        execution.executionState == "missed"
        execReport.status == "missed"

        cleanup:
        Promises.promiseFactory = previousFactory

        where:
        triggerNotificationCalled | notification
        0 | null
        1 | new Notification(eventTrigger: "onfailure",type: "url",format:"json",content: "http://mywebhook.com")
    }

      def "use referenced job project if enabled"() {
        given:

        def orgProject = 'prgProj'
        def jobProj = 'testproj'
        service.frameworkService = Mock(FrameworkService) {
            0 * filterNodeSet(null, orgProject)
            1 * filterNodeSet(null, jobProj)
            1 * getProjectGlobals(*_) >> [:]
            _ * getFrameworkPropertiesMap() >> [:]
            _ * getProjectProperties(_) >> [:]
            0 * _(*_)
        }

            service.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * filterAuthorizedNodes(*_)
            }
        service.storageService = Mock(StorageService) {
            1 * storageTreeWithContext(_)
        }
        service.jobStateService = Mock(JobStateService) {
            1 * jobServiceWithAuthContext(_)
        }
        service.rundeckNodeService = Mock(NodeService){}

        Execution se = new Execution(
                argString: "-test args",
                user: "testuser",
                project: jobProj,
                loglevel: 'WARN',
                doNodedispatch: false
        )

        def origContext = Mock(StepExecutionContext){
            getFrameworkProject() >> orgProject
            getStepContext() >> []

        }

        when:
        def val = service.createContext(se, origContext, null, null, null, null, null,
                null, null, null, null, null, null, null, true)
        then:
        val != null
        val.getNodeService() != null
      }

    def "isH2Datasource returns true when databaseProductName is H2"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'H2' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            service.isH2Datasource()
    }

    def "isH2Datasource returns false when databaseProductName is not H2"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'PostgreSQL' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            !service.isH2Datasource()
    }

    def "isMySqlDatasource returns true when databaseProductName is MySQL"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'MySQL' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            service.isMySqlDatasource()
    }

    def "isMySqlDatasource returns true when databaseProductName is MariaDB"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'MariaDB' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            service.isMySqlDatasource()
    }

    def "isMySqlDatasource returns false when databaseProductName is not MySQL or MariaDB"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'PostgreSQL' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            !service.isMySqlDatasource()
    }

    def "isOracleDatasource returns true when databaseProductName is Oracle"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'Oracle' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            service.isOracleDatasource()
    }

    def "isOracleDatasource returns false when databaseProductName is not Oracle"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'PostgreSQL' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            !service.isOracleDatasource()
    }

    def "getCriteriaScenarios returns single MySQL-specific criteria when datasource is MySQL"() {
        given:
            service.metaClass.isH2Datasource = { -> false }
            service.metaClass.isMySqlDatasource = { -> true }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBeansOfType(JobQuery) >> [:]
            }
            def query = new ExecutionQuery()
        when:
            def scenarios = service.getCriteriaScenarios(query)
        then:
            scenarios.size() == 1
        cleanup:
            service.metaClass = null
    }

    def "getCriteriaScenarios returns single Oracle-specific criteria when datasource is Oracle"() {
        given:
            service.metaClass.isH2Datasource = { -> false }
            service.metaClass.isMySqlDatasource = { -> false }
            service.metaClass.isOracleDatasource = { -> true }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBeansOfType(JobQuery) >> [:]
            }
            def query = new ExecutionQuery()
        when:
            def scenarios = service.getCriteriaScenarios(query)
        then:
            scenarios.size() == 1
        cleanup:
            service.metaClass = null
    }

    def "isSqlServerDatasource returns true when databaseProductName is Microsoft SQL Server"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'Microsoft SQL Server' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            service.isSqlServerDatasource()
    }

    def "isSqlServerDatasource returns false when databaseProductName is not Microsoft SQL Server"() {
        given:
            def mockMetaData = Mock(DatabaseMetaData) { getDatabaseProductName() >> 'PostgreSQL' }
            def mockConn = Mock(Connection) { getMetaData() >> mockMetaData }
            def mockDs = Mock(DataSource) { getConnection() >> mockConn }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBean('dataSource', DataSource) >> mockDs
            }
        expect:
            !service.isSqlServerDatasource()
    }

    def "getCriteriaScenarios uses DATEDIFF_BIG durations when datasource is SQL Server"() {
        given:
            service.metaClass.isH2Datasource = { -> false }
            service.metaClass.isMySqlDatasource = { -> false }
            service.metaClass.isOracleDatasource = { -> false }
            service.metaClass.isSqlServerDatasource = { -> true }
            service.applicationContext = Mock(org.springframework.context.ApplicationContext) {
                getBeansOfType(JobQuery) >> [:]
            }
            def recorder = new SqlProjectionRecorder()
        when:
            def scenarios = service.getCriteriaScenarios(new ExecutionQuery())
            recorder.run(scenarios[0])
            def durations = recorder.sqlProjections.findAll { it.contains('duration') }
        then:
            scenarios.size() == 1
            durations.size() == 3
            durations.every { it.contains('DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000') }
            !durations.any { it.contains('date_completed - date_started') }
        cleanup:
            service.metaClass = null
    }

    def "isSqlCompatible uses a DATEDIFF_BIG duration when datasource is SQL Server"() {
        given:
            service.metaClass.isH2Datasource = { -> false }
            service.metaClass.isMySqlDatasource = { -> false }
            service.metaClass.isOracleDatasource = { -> false }
            service.metaClass.isSqlServerDatasource = { -> true }
            def recorder = new SqlProjectionRecorder()
            Execution.metaClass.static.createCriteria = { ->
                new Expando(list: { Map args, Closure criteria -> recorder.run(criteria); [] })
            }
        when:
            def result = service.isSqlCompatible()
        then:
            result
            recorder.sqlProjections == ['DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000 as durationSum']
        cleanup:
            GroovySystem.metaClassRegistry.removeMetaClass(Execution)
            service.metaClass = null
    }

    def "isSqlCompatible returns false without propagating exception when criteria throws"() {
        given:
            service.metaClass.isH2Datasource = { -> false }
            Execution.metaClass.static.createCriteria = { -> throw new RuntimeException("SQL error") }
        when:
            def result = service.isSqlCompatible()
        then:
            !result
            noExceptionThrown()
        cleanup:
            GroovySystem.metaClassRegistry.removeMetaClass(Execution)
            service.metaClass = null
    }

    def "metrics data from criteria result"(){
        given:
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            def critresult=[
                count:3,
                durationMax: new Long(1L),
                durationMin: new Long(2L),
                durationSum: new Long(3L),
            ]
        when:
            def result = service.metricsDataFromCriteriaResult(critresult)
        then:
        result.total == 3
        result.duration.average == 1000L
        result.duration.min == 2000L
        result.duration.max == 1000L
    }

    @Unroll
    def "metrics data from criteria result with durations in seconds does not depend on time zone #tz"() {
        given:
            def originalTz = TimeZone.getDefault()
            TimeZone.setDefault(TimeZone.getTimeZone(tz))
            def critresult = [count: 2L, durationMax: 90000L, durationMin: 1L, durationSum: 90001L]
        when:
            def result = service.metricsDataFromCriteriaResult(critresult)
        then: "a 25 hour max duration is not wrapped at 24 hours or shifted by the time zone offset"
            result.duration.max == 90000L * 1000L
            result.duration.min == 1000L
            result.duration.average == 90001L * 1000L / 2
        cleanup:
            TimeZone.setDefault(originalTz)
        where:
            tz << ['UTC', 'America/Denver', 'Asia/Kolkata']
    }

    @Unroll
    def "metrics data from criteria result with #description durations returns zero durations"() {
        given:
            def critresult = [count: count, durationMax: duration, durationMin: duration, durationSum: duration]
        when:
            def result = service.metricsDataFromCriteriaResult(critresult)
        then:
            result.total == count
            result.duration.average == 0
            result.duration.max == 0
            result.duration.min == 0
        where:
            description                          | count | duration
            'zero (all executions under 1s)'     | 1L    | 0L
            'null (no completed executions yet)' | 2L    | null
    }

    def "metrics data from projection result"(){
        given:
            Date now = new Date()
            Date dateStarted1 = now
            Date dateStarted2 = now
            Date dateStarted3 = now
            Date dateCompleted = now
            use (TimeCategory) {
                dateStarted1 = now - 9.minute
                dateStarted2 = now - 4.minute
                dateStarted3 = now - 2.minute
            }
            def projresult = [
                [dateStarted: new Timestamp(dateStarted1.time), dateCompleted: new Timestamp(dateCompleted.time)],
                [dateStarted: new Timestamp(dateStarted2.time), dateCompleted: new Timestamp(dateCompleted.time)],
                [dateStarted: new Timestamp(dateStarted3.time), dateCompleted: new Timestamp(dateCompleted.time)]
            ]
        when:
            def result = service.metricsDataFromProjectionResult(projresult)
        then:
            result.total == 3
            result.duration.average == 5L * 60L * 1000L
            result.duration.min == 2L * 60L * 1000L
            result.duration.max == 9L * 60L * 1000L
    }

    def "metrics from projection results no errors if null dateCompleted is extracted"(){
        given:
        Date now = new Date()
        Date dateStarted1 = now
        Date dateStarted2 = now
        Date dateStarted3 = now
        Date dateCompleted = now
        use (TimeCategory) {
            dateStarted1 = now - 9.minute
            dateStarted2 = now - 4.minute
            dateStarted3 = now - 2.minute
        }
        def projresult = [
                [dateStarted: new Timestamp(dateStarted1.time), dateCompleted: null],
                [dateStarted: new Timestamp(dateStarted2.time), dateCompleted: new Timestamp(dateCompleted.time)],
                [dateStarted: new Timestamp(dateStarted3.time), dateCompleted: new Timestamp(dateCompleted.time)]
        ]
        when:
        def result = service.metricsDataFromProjectionResult(projresult)
        then:
        noExceptionThrown()
        result.total == 3
        result.duration.average == 120000.0
        result.duration.min == 120000
        result.duration.max == 240000
    }

    def "metrics from projection results when all executions are running"(){
        given:
        Date now = new Date()
        def projresult = [
                [dateStarted: new Timestamp(now.time), dateCompleted: null, status: 'running'],
                [dateStarted: new Timestamp(now.time), dateCompleted: null, status: 'running']
        ]
        when:
        def result = service.metricsDataFromProjectionResult(projresult)
        then:
        noExceptionThrown()
        result.total == 2
        result.duration.average == 0
        result.duration.min == null
        result.duration.max == null
    }

    def "load additional listener"(){
        when:
            def result = service.loadAdditionalListeners([])
        then:
            result.size() == 1
            result[0].class.name == WorkflowExecutionListenerTest.class.name
    }

    def "should add additional listener to original listeners"() {
        given:
            def initialListeners = [
                    new LogFlusher(),
                    new LogFlusher()
            ]
        when:
            def result = service.loadAdditionalListeners(initialListeners)
        then:
            result.size() == 3
            result.containsAll(initialListeners)
    }

    def "should not fail if there is no additional listeners"() {
        given:
            ServiceLoader.metaClass.static.load = { Class clazz ->
                return null
            }
            def initialListeners = [
                    new LogFlusher(),
                    new LogFlusher()
            ]
        when:
            def result = service.loadAdditionalListeners(initialListeners)
        then:
            result.size() == 2
            result.containsAll(initialListeners)
    }

    def "updateScheduledExecStatistics calls jobStatsDataProvider with correct parameters"() {
        given: "a job UUID and execution details"
            def jobUuid = UUID.randomUUID().toString()
            def executionId = 123L
            def executionTime = 5000L
            def status = "succeeded"
            def dateCompleted = new Date()
            def mockJobStatsDataProvider = Mock(GormJobStatsDataProvider)
            service.jobStatsDataProvider = mockJobStatsDataProvider

        when: "updateScheduledExecStatistics is called"
            def result = service.updateScheduledExecStatistics(jobUuid, executionId, executionTime, status, dateCompleted)

        then: "jobStatsDataProvider is called with correct parameters"
            1 * mockJobStatsDataProvider.updateJobStats(jobUuid, executionId, executionTime, status, dateCompleted) >> true
            result == true
    }

    def "updateScheduledExecStatistics passes status and dateCompleted correctly"() {
        given: "different execution statuses"
            def jobUuid = UUID.randomUUID().toString()
            def executionId = 456L
            def executionTime = 3000L
            def dateCompleted = new Date()
            def mockJobStatsDataProvider = Mock(GormJobStatsDataProvider)
            service.jobStatsDataProvider = mockJobStatsDataProvider

        when: "updateScheduledExecStatistics is called with failed status"
            def result = service.updateScheduledExecStatistics(jobUuid, executionId, executionTime, "failed", dateCompleted)

        then: "status and dateCompleted are passed correctly"
            1 * mockJobStatsDataProvider.updateJobStats(jobUuid, executionId, executionTime, "failed", dateCompleted) >> true
            result == true
    }


    @Unroll
    def "executeAsyncBegin rejects options not declared on the job when flag enabled (RUN-4693 #4)"() {
        given: "an execution whose argString carries an option not declared on the job"
        def project = 'TestProject'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                argString: '-declared x -ghost y',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo hi'])]
                )
        )
        execution.save(flush: true)
        def scheduledExecution = new ScheduledExecution(jobName: 'j', project: project, workflow: execution.workflow)
        scheduledExecution.addToOptions(new Option(name: 'declared', enforced: false))
        scheduledExecution.save(flush: true)

        def framework = Mock(IFramework) { getFrameworkNodeName() >> 'n' }
        def authContext = Mock(UserAndRolesAuthContext)
        def loghandler = Mock(ExecutionLogWriter) {
            filepath >> new File('/tmp/test.log')
            openStream() >> {}
        }
        service.loggingService = Mock(LoggingService) { openLogWriter(_, _, _, _) >> loghandler }
        service.frameworkService = Mock(FrameworkService) { getDefaultInputCharsetForProject(_) >> 'UTF-8' }
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS, false) >> true
        }
        service.grailsLinkGenerator = Mock(LinkGenerator)
        service.metricService = Mock(MetricService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        when:
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "the execution fails to start and the undeclared option is reported in the log output"
        result == null
        1 * loghandler.logError({ String m -> m.contains('Execution rejected') && m.contains('ghost') })
    }

    def "executeAsyncBegin does NOT reject undeclared options by default (flag off) (RUN-4693 #4)"() {
        given: "an execution whose argString carries an option not declared on the job, with the reject control at its default (off)"
        def project = 'TestProject'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                argString: '-declared x -ghost y',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo hi'])]
                )
        )
        execution.save(flush: true)
        def scheduledExecution = new ScheduledExecution(jobName: 'j', project: project, workflow: execution.workflow)
        scheduledExecution.addToOptions(new Option(name: 'declared', enforced: false))
        scheduledExecution.save(flush: true)

        def framework = Mock(IFramework) { getFrameworkNodeName() >> 'n' }
        def authContext = Mock(UserAndRolesAuthContext)
        def loghandler = Mock(ExecutionLogWriter) {
            filepath >> new File('/tmp/test.log')
            openStream() >> {}
        }
        service.loggingService = Mock(LoggingService) { openLogWriter(_, _, _, _) >> loghandler }
        service.frameworkService = Mock(FrameworkService) { getDefaultInputCharsetForProject(_) >> 'UTF-8' }
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS, false) >> false
        }
        service.grailsLinkGenerator = Mock(LinkGenerator)
        service.metricService = Mock(MetricService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        when:
        service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "the undeclared option is NOT rejected (no rejection is logged); it passes through"
        0 * loghandler.logError({ String m -> m.contains('Execution rejected') })
    }

    def "executeAsyncBegin workflow modification - workflow updated when isUpdateWorkflowDataValues is #updateWorkflowDataValues"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def jobname = 'testJob'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'original command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: jobname,
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> Mock(WorkflowExecutionItem) {
                getWorkflow() >> Mock(IWorkflow)
            }
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        and: "execution lifecycle handler setup"
        def mockNewWorkflow = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def mockNewContext = Mock(StepExecutionContext)
        def mockLifecycleStatus = Mock(ExecutionLifecycleStatus) {
            isUseNewValues() >> useNewValues
            isUpdateWorkflowDataValues() >> updateWorkflowDataValues
            getExecutionContext() >> (useNewValues ? mockNewContext : null)
            getWorkflow() >> (updateWorkflowDataValues ? mockNewWorkflow : null)
        }
        def mockHandler = Mock(ExecutionLifecycleComponentHandler) {
            beforeWorkflowIsSet(_, _) >> Optional.of(mockLifecycleStatus)
        }
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> mockHandler
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "workflow is updated based on lifecycle status"
        1 * service.workflowService.createWorkflowStateListenerForExecution(
                execution,
                { workflow ->
                    if (updateWorkflowDataValues && useNewValues) {
                        workflow == mockNewWorkflow.workflow
                    } else {
                        true // original workflow
                    }
                },
                framework,
                authContext,
                _,
                _
        )

        where:
        useNewValues | updateWorkflowDataValues
        true         | true
        true         | false
        false        | true
        false        | false
    }

    def "executeAsyncBegin records the execution start for the running-executions gauge"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'original command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: 'testJob',
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> Mock(WorkflowExecutionItem) {
                getWorkflow() >> Mock(IWorkflow)
            }
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)
        service.micrometerExecutionMetricsService = Mock(MicrometerExecutionMetricsService)

        and: "execution lifecycle handler setup"
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> Mock(ExecutionLifecycleComponentHandler) {
                beforeWorkflowIsSet(_, _) >> Optional.empty()
            }
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "the execution start is recorded, using the same execution reference passed in"
        result != null
        1 * service.micrometerExecutionMetricsService.recordExecutionStart(execution)

        cleanup:
        result?.thread?.interrupt()
    }

    def "executeAsyncBegin registers a StepNodeUsageWorkflowListener for step_node_seconds tracking"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'original command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: 'testJob',
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> Mock(WorkflowExecutionItem) {
                getWorkflow() >> Mock(IWorkflow)
            }
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)
        service.micrometerExecutionMetricsService = Mock(MicrometerExecutionMetricsService)

        and: "execution lifecycle handler setup"
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> Mock(ExecutionLifecycleComponentHandler) {
                beforeWorkflowIsSet(_, _) >> Optional.empty()
            }
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "the constructed workflow execution listener set includes a StepNodeUsageWorkflowListener"
        result != null
        def multiListener = result.thread.context.workflowExecutionListener
        multiListener.listenerList.any { it instanceof StepNodeUsageWorkflowListener }

        cleanup:
        result?.thread?.interrupt()
    }

    def "executeAsyncBegin workflow modification - execution context updated when useNewValues is true"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def jobname = 'testJob'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: jobname,
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getPluginRegistry() >> Mock(PluginRegistry)
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> Mock(WorkflowExecutionItem) {
                getWorkflow() >> Mock(IWorkflow)
            }
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
            //createPeriodicCheckpoint(_) >> Mock(Consumer)
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        and: "execution lifecycle handler with new context"
        def mockNewContext = Mock(StepExecutionContext) {
            getDataContext() >> [newKey: 'newValue']
        }
        def mockLifecycleStatus = Mock(ExecutionLifecycleStatus) {
            isUseNewValues() >> true
            isUpdateWorkflowDataValues() >> false
            getExecutionContext() >> mockNewContext
            getWorkflow() >> null
        }
        def mockHandler = Mock(ExecutionLifecycleComponentHandler) {
            beforeWorkflowIsSet(_, _) >> Optional.of(mockLifecycleStatus)
        }
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> mockHandler
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "execution context should be updated"
        1 * mockHandler.beforeWorkflowIsSet(_, _) >> Optional.of(mockLifecycleStatus)
        result != null
    }

    def "executeAsyncBegin workflow modification - original workflow preserved when conditions are false"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def jobname = 'testJob'
        def originalWorkflow = new Workflow(
                keepgoing: true,
                commands: [new CommandExec([adhocRemoteString: 'original command'])]
        )
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: originalWorkflow
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: jobname,
                project: project,
                workflow: originalWorkflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        def originalWorkflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getPluginRegistry() >> Mock(PluginRegistry)
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> originalWorkflowItem
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        and: "execution lifecycle handler with useNewValues false"
        def mockLifecycleStatus = Mock(ExecutionLifecycleStatus) {
            isUseNewValues() >> false
            isUpdateWorkflowDataValues() >> false
            getExecutionContext() >> null
            getWorkflow() >> null
        }
        def mockHandler = Mock(ExecutionLifecycleComponentHandler) {
            beforeWorkflowIsSet(_, _) >> Optional.of(mockLifecycleStatus)
        }
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> mockHandler
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "original workflow is preserved"
        1 * service.workflowService.createWorkflowStateListenerForExecution(
                execution,
                originalWorkflowItem.workflow,
                framework,
                authContext,
                _,
                _
        )
        result != null
    }

    def "executeAsyncBegin workflow modification - handles null executionLifecycleStatus"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def jobname = 'testJob'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: jobname,
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        def originalWorkflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            //createSimplePluginLoader(_, _, _) >> Mock(PluginLoaderService)
            getPluginRegistry() >> Mock(PluginRegistry)
            getRundeckPluginRegistry() >> Mock(PluginRegistry)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> originalWorkflowItem
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
            //createPeriodicCheckpoint(_) >> Mock(Consumer)
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        and: "execution lifecycle handler returns empty Optional"
        def mockHandler = Mock(ExecutionLifecycleComponentHandler) {
            beforeWorkflowIsSet(_, _) >> Optional.empty()
        }
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> mockHandler
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "original workflow is preserved and no errors occur"
        1 * service.workflowService.createWorkflowStateListenerForExecution(
                execution,
                originalWorkflowItem.workflow,
                framework,
                authContext,
                _,
                _
        )
        result != null
    }

    def "executeAsyncBegin workflow modification - handles null executionLifecyclePluginExecHandler"() {
        given: "an execution with scheduled job"
        def project = 'TestProject'
        def jobname = 'testJob'
        def execution = new Execution(
                project: project,
                user: 'testuser',
                dateStarted: new Date(),
                status: 'running',
                loglevel: 'INFO',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test command'])]
                )
        )
        execution.save(flush: true)

        def scheduledExecution = new ScheduledExecution(
                jobName: jobname,
                project: project,
                workflow: execution.workflow
        )
        scheduledExecution.save(flush: true)

        and: "mocked services"
        def framework = Mock(IFramework) {
            getFrameworkNodeName() >> 'testNode'
        }
        def authContext = Mock(UserAndRolesAuthContext)

        def originalWorkflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }

        service.loggingService = Mock(LoggingService) {
            openLogWriter(_, _, _, _) >> Mock(ExecutionLogWriter) {
                filepath >> new File('/tmp/test.log')
                openStream() >> {}
            }
        }
        service.pluginService = Mock(PluginService) {
            getPluginRegistry() >> Mock(PluginRegistry)
            getRundeckPluginRegistry() >> Mock(PluginRegistry) {
                createPluggableService(_) >> Mock(PluggableProviderService)
            }
            createSimplePluginLoader(_, _, _) >> Mock(SimplePluginProviderLoader)
        }
        service.frameworkService = Mock(FrameworkService) {
            getDefaultInputCharsetForProject(_) >> 'UTF-8'
            getProjectProperties(_) >> [:]
            getFrameworkPropertiesMap() >> [:]
        }

        service.executionUtilService = Mock(ExecutionUtilService) {
            createExecutionItemForWorkflow(_,_) >> originalWorkflowItem
        }
        service.workflowService = Mock(WorkflowService) {
            createWorkflowStateListenerForExecution(*_) >> Mock(WorkflowExecutionListener)
        }
        service.logFileStorageService = Mock(LogFileStorageService) {
        }
        service.metricService = Mock(MetricService)
        service.configurationService = Mock(ConfigurationService)
        service.grailsLinkGenerator   = Mock(LinkGenerator)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
        service.storageService = Mock(StorageService)
        service.jobStateService = Mock(JobStateService)
        service.notificationService = Mock(NotificationService)
        service.fileUploadService = Mock(FileUploadService)
        service.sysThreadBoundOut = new ThreadBoundOutputStream(System.out)
        service.sysThreadBoundErr = new ThreadBoundOutputStream(System.err)

        and: "execution lifecycle handler is null"
        service.executionLifecycleComponentService = Mock(ExecutionLifecycleComponentService) {
            getExecutionLifecyclePluginConfigSetForJob(_) >> Mock(PluginConfigSet)
            getExecutionHandler(_, _) >> null
        }

        when: "executeAsyncBegin is called"
        def result = service.executeAsyncBegin(framework, authContext, execution, scheduledExecution)

        then: "original workflow is preserved and no errors occur"
        1 * service.workflowService.createWorkflowStateListenerForExecution(
                execution,
                originalWorkflowItem.workflow,
                framework,
                authContext,
                _,
                _
        )
        result != null
    }

    def "runSubworkflowExecutionItem should execute subworkflow successfully"() {
        given: "a SubWorkflowExecutionItem with a valid workflow"
        def workflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def runnerItem = Mock(SubWorkflowExecutionItem) {
            getSubWorkflow() >> workflowItem
        }

        and: "mocked services"
        def framework = Mock(Framework)
        def wservice = Mock(WorkflowExecutionService)
        def executionListener = Mock(ExecutionListener)

        framework.getWorkflowExecutionService() >> wservice

        def context = Mock(StepExecutionContext) {
            getFramework() >> framework
            getExecutionListener() >> executionListener
        }

        and: "successful workflow result"
        def successResult = [
                result: [
                        success: true,
                        stepFailures: [:]
                ],
                interrupt: false
        ]

        service.metricService = Mock(MetricService) {
            withTimer(_, _, _) >> { String className, String name, Closure closure ->
                closure()
                successResult
            }
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            runRefJobWithTimer(_, _, _, _) >> successResult
        }

        and: "result closures"
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }

        when: "runSubworkflowExecutionItem is called"
        def result = service.runSubworkflowExecutionItem(context, runnerItem, createFailure, createSuccess)

        then: "it returns a success result"
        result instanceof StepExecutionResultImpl
        result.success
    }

    def "runSubworkflowExecutionItem maps the latest nested Key/Value data to the parent step when success is #success"() {
        given: "a subworkflow with an earlier step value and a later aggregate Key/Value capture"
        def workflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def runnerItem = Mock(SubWorkflowExecutionItem) {
            getSubWorkflow() >> workflowItem
        }
        def nestedOutput = new DataOutput(ContextView.global())
        nestedOutput.addOutput(
                ContextView.step(3),
                'data',
                ['rba-mark': 'RBA_MARK node=earlier ts=5122']
        )
        def filter = new KeyValueDataLogFilterPlugin(
                regex: '.*(RBA_MARK\\s+.*?ts=\\d+).*',
                name: 'rba-mark',
                logData: false,
                invalidKeyPattern: null
        )
        def filterContext = Mock(PluginLoggingContext) {
            getOutputContext() >> nestedOutput
        }
        def event = Mock(LogEventControl) {
            getMessage() >> 'runner output: RBA_MARK node=test ts=5122'
            getEventType() >> 'log'
            getLoglevel() >> LogLevel.NORMAL
        }
        filter.init(filterContext)
        filter.handleEvent(filterContext, event)
        filter.complete(filterContext)
        nestedOutput.addOutput(ContextView.step(7), 'result', [status: 'captured'])
        def stepFailures = success
                ? [:]
                : [1: new StepExecutionResultImpl(null, StepFailureReason.PluginFailed, 'nested failed')]
        def nestedResult = Mock(WorkflowExecutionResult) {
            isSuccess() >> success
            getSharedContext() >> nestedOutput.sharedContext
            getStepFailures() >> stepFailures
        }
        def workflowResult = [result: nestedResult, interrupt: false]

        and: "a parent context with an output context"
        def framework = Mock(Framework) {
            getWorkflowExecutionService() >> Mock(WorkflowExecutionService)
        }
        def parentOutput = new DataOutput(ContextView.step(3))
        def context = Mock(StepExecutionContext) {
            getFramework() >> framework
            getExecutionListener() >> Mock(ExecutionListener)
            getOutputContext() >> parentOutput
        }
        service.metricService = Mock(MetricService) {
            withTimer(_, _, _) >> { String className, String name, Closure closure ->
                closure()
                workflowResult
            }
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            runRefJobWithTimer(_, _, _, _) >> workflowResult
        }

        when:
        def result = service.runSubworkflowExecutionItem(
                context,
                runnerItem,
                { FailureReason reason, String msg -> new StepExecutionResultImpl(null, reason, msg) },
                { new StepExecutionResultImpl() }
        )
        def combinedResultData = new WFSharedContext()
        new NodeFirstWorkflowExecutor(Mock(IFramework)).combineResultData(
                3,
                parentOutput,
                combinedResultData,
                result
        )

        then:
        result.success == success
        parentOutput.sharedContext.getData(ContextView.global()) == null
        parentOutput.sharedContext.getData(ContextView.step(3)).getData() == [
                data: ['rba-mark': 'RBA_MARK node=test ts=5122']
        ]
        parentOutput.sharedContext.getData(ContextView.step(7)) == null
        combinedResultData.getData(ContextView.global()).getData() == [
                data: ['rba-mark': 'RBA_MARK node=test ts=5122']
        ]

        where:
        success << [true, false]
    }


    def "runSubworkflowExecutionItem should handle workflow execution failure"() {
        given: "a SubWorkflowExecutionItem with a valid workflow"
        def workflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def runnerItem = Mock(SubWorkflowExecutionItem) {
            getSubWorkflow() >> workflowItem
        }

        and: "mocked services"
        def framework = Mock(Framework)
        def wservice = Mock(WorkflowExecutionService)
        def executionListener = Mock(ExecutionListener)

        framework.getWorkflowExecutionService() >> wservice

        def context = Mock(StepExecutionContext) {
            getFramework() >> framework
            getExecutionListener() >> executionListener
        }

        and: "failed workflow result"
        def failureResult = [
                result: [
                        success: false,
                        stepFailures: [
                                '1': [failureMessage: 'Step 1 failed'],
                                '2': [failureMessage: 'Step 2 failed']
                        ]
                ],
                interrupt: false
        ]

        service.metricService = Mock(MetricService) {
            withTimer(_, _, _) >> { String className, String name, Closure closure ->
                closure()
                failureResult
            }
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            runRefJobWithTimer(_, _, _, _) >> failureResult
        }

        and: "result closures"
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }

        when: "runSubworkflowExecutionItem is called"
        def result = service.runSubworkflowExecutionItem(context, runnerItem, createFailure, createSuccess)

        then: "it returns a plugin failure with error messages"
        result instanceof StepExecutionResultImpl
        !result.success
        result.failureReason == StepFailureReason.PluginFailed
        result.failureMessage.contains("Step 1: Step 1 failed")
        result.failureMessage.contains("Step 2: Step 2 failed")
    }

    def "runSubworkflowExecutionItem should handle workflow interruption"() {
        given: "a SubWorkflowExecutionItem with a valid workflow"
        def workflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def runnerItem = Mock(SubWorkflowExecutionItem) {
            getSubWorkflow() >> workflowItem
        }

        and: "mocked services"
        def framework = Mock(Framework)
        def wservice = Mock(WorkflowExecutionService)
        def executionListener = Mock(ExecutionListener)

        framework.getWorkflowExecutionService() >> wservice

        def context = Mock(StepExecutionContext) {
            getFramework() >> framework
            getExecutionListener() >> executionListener
        }

        and: "interrupted workflow result"
        def interruptedResult = [
                result: [
                        success: true,
                        stepFailures: [:]
                ],
                interrupt: true
        ]

        service.metricService = Mock(MetricService) {
            withTimer(_, _, _) >> { String className, String name, Closure closure ->
                closure()
                interruptedResult
            }
        }
        service.executionUtilService = Mock(ExecutionUtilService) {
            runRefJobWithTimer(_, _, _, _) >> interruptedResult
        }

        and: "result closures"
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }

        when: "runSubworkflowExecutionItem is called"
        def result = service.runSubworkflowExecutionItem(context, runnerItem, createFailure, createSuccess)

        then: "it returns a plugin failure"
        result instanceof StepExecutionResultImpl
        !result.success
        result.failureReason == StepFailureReason.PluginFailed
    }

    def "runSubworkflowExecutionItem should handle exceptions during execution"() {
        given: "a SubWorkflowExecutionItem with a valid workflow"
        def workflowItem = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow)
        }
        def runnerItem = Mock(SubWorkflowExecutionItem) {
            getSubWorkflow() >> workflowItem
        }

        and: "mocked services that throw exception"
        def framework = Mock(Framework)
        def wservice = Mock(WorkflowExecutionService)
        def executionListener = Mock(ExecutionListener)

        framework.getWorkflowExecutionService() >> wservice

        def context = Mock(StepExecutionContext) {
            getFramework() >> framework
            getExecutionListener() >> executionListener
        }

        and: "metric service that throws exception"
        service.metricService = Mock(MetricService) {
            withTimer(_, _, _) >> { String className, String name, Closure closure ->
                throw new RuntimeException("Test exception")
            }
        }

        and: "result closures"
        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }

        when: "runSubworkflowExecutionItem is called"
        service.runSubworkflowExecutionItem(context, runnerItem, createFailure, createSuccess)

        then: "it throws a StepException"
        def exception = thrown(StepException)
        exception.message.contains("Error executing runner workflow")
        exception.failureReason == StepFailureReason.Unknown

        and: "logs the error"
        1 * executionListener.log(0, { it.contains("Error executing runner workflow") })
    }

    def "respondExecutionsJson includes summary for adhoc executions without executionSummary"() {
        given:
        def job = new ScheduledExecution(createJobParams())
        Execution adhoc = new Execution(project: 'AProject', user: 'bob', dateStarted: new Date())
        adhoc.setWorkflowData(new Workflow(commands: [new CommandExec(adhocRemoteString: 'echo hello')]))
        Execution jobExec = new Execution(
                project: 'AProject',
                user: 'bob',
                dateStarted: new Date(),
                scheduledExecution: job,
                workflow: new Workflow(commands: [new CommandExec(adhocRemoteString: 'test buddy')])
        )
        service.apiService = Mock(ApiService)

        when:
        service.respondExecutionsJson(null, null, [adhoc, jobExec], [:], new ExecutionQuery(executionSummary: summary))

        then:
        1 * service.apiService.respondExecutionsJson(_, _, _, _) >> { args ->
            List<Map> execlist = args[2]
            assert execlist[0].summary == 'echo hello'
            assert execlist[1].summary == expectedJobSummary
            null
        }

        where:
        summary | expectedJobSummary
        false   | null
        true    | 'test buddy'
    }

    def "respondExecutionsJson omits summary for deleted-job executions without executionSummary"() {
        given:
        Execution deletedJobExec = new Execution(
                project: 'AProject',
                user: 'bob',
                dateStarted: new Date(),
                jobUuid: UUID.randomUUID().toString(),
                workflow: new Workflow(commands: [new CommandExec(adhocRemoteString: 'test buddy')])
        )
        service.apiService = Mock(ApiService)

        when:
        service.respondExecutionsJson(null, null, [deletedJobExec], [:], new ExecutionQuery(executionSummary: summary))

        then:
        deletedJobExec.scheduledExecution == null
        deletedJobExec.isJobDeleted()
        1 * service.apiService.respondExecutionsJson(_, _, _, _) >> { args ->
            List<Map> execlist = args[2]
            assert execlist[0].summary == expectedSummary
            null
        }

        where:
        summary | expectedSummary
        false   | null
        true    | 'test buddy'
    }

    def "createExecutionLogMDCdata includes command for adhoc execution with workflow json"() {
        given:
        Execution adhoc = new Execution(project: 'AProject', user: 'bob', dateStarted: new Date())
        adhoc.setWorkflowData(new Workflow(commands: [new CommandExec(adhocRemoteString: 'echo hello')]))

        when:
        def (Map mdcprops, String message) = service.createExecutionLogMDCdata(adhoc)

        then:
        mdcprops.command == 'echo hello'
        message.contains(' command: echo hello')
    }
}

/**
 * Criteria delegate for tests: records sqlProjection SQL and ignores other criteria calls
 */
class SqlProjectionRecorder {
    List<String> sqlProjections = []

    void run(Closure criteria) {
        Closure c = (Closure) criteria.clone()
        c.delegate = this
        c.resolveStrategy = Closure.DELEGATE_FIRST
        c.call()
    }

    void projections(Closure c) {
        run(c)
    }

    void sqlProjection(String sql, String alias, Object type) {
        sqlProjections << sql
    }

    def methodMissing(String name, Object args) {
        null
    }
}
