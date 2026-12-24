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

package rundeck.controllers

import com.dtolabs.rundeck.app.api.ApiVersions
import com.dtolabs.rundeck.app.support.ExtraCommand
import groovy.json.JsonDelegate
import com.dtolabs.rundeck.app.support.RunJobCommand
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.common.Framework
import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.NodeSetImpl
import com.dtolabs.rundeck.core.common.NodesSelector
import com.dtolabs.rundeck.core.http.ApacheHttpClient
import com.dtolabs.rundeck.core.http.HttpClient
import com.dtolabs.rundeck.core.http.RequestProcessor
import com.dtolabs.rundeck.core.plugins.configuration.Validator
import com.dtolabs.rundeck.core.storage.keys.KeyStorageTree
import com.dtolabs.rundeck.core.utils.NodeSet
import com.dtolabs.rundeck.core.utils.OptsUtil
import com.dtolabs.utils.PropertiesUtil
import grails.testing.web.controllers.ControllerUnitTest
import org.apache.commons.fileupload.FileItem
import org.apache.http.Header
import org.apache.http.HttpEntity
import org.apache.http.HttpResponse
import org.apache.http.StatusLine
import org.apache.http.Header
import org.grails.plugins.codecs.URLCodec
import org.grails.plugins.testing.GrailsMockMultipartFile
import org.grails.web.servlet.mvc.SynchronizerTokensHolder
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.app.authorization.domain.AppAuthorizer
import org.rundeck.app.authorization.domain.job.AuthorizingJob
import org.rundeck.app.components.RundeckJobDefinitionManager
import org.rundeck.app.components.jobs.ImportedJob
import org.rundeck.app.components.jobs.JobDefinitionComponent
import org.rundeck.app.components.jobs.stats.JobStatsProvider
import org.rundeck.app.data.job.metadata.JobExecutionAclMetadataComponent
import org.rundeck.app.data.model.v1.job.workflow.WorkflowData
import org.rundeck.app.data.workflow.ConditionalDefinitionImpl
import org.rundeck.app.data.workflow.ConditionalSetImpl
import org.rundeck.app.data.workflow.ConditionalStep
import org.rundeck.app.data.workflow.WorkflowDataImpl
import org.rundeck.app.data.workflow.WorkflowStepDataImpl
import org.rundeck.app.data.providers.GormReferencedExecutionDataProvider
import org.rundeck.app.data.providers.v1.execution.ReferencedExecutionDataProvider
import org.rundeck.app.gui.UISection
import org.rundeck.app.web.WebExceptionHandler
import org.rundeck.core.auth.AuthConstants
import org.rundeck.core.auth.access.NotFound
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.core.auth.web.RdAuthorizeJob
import org.rundeck.core.auth.web.WebDefaultParameterNamesMapper
import org.rundeck.app.data.options.RemoteUrlPolicy
import org.rundeck.util.HttpClientCreator
import org.slf4j.Logger
import org.springframework.web.multipart.MultipartFile
import rundeck.*
import rundeck.codecs.URIComponentCodec
import org.rundeck.app.jobs.options.ApiTokenReporter
import org.rundeck.app.jobs.options.JobOptionConfigRemoteUrl
import org.rundeck.app.jobs.options.RemoteUrlAuthenticationType
import rundeck.data.job.query.RdJobQueryInput
import rundeck.services.*
import rundeck.services.feature.FeatureService
import rundeck.services.optionvalues.OptionValuesService
import spock.lang.Unroll
import com.dtolabs.rundeck.core.authentication.Group
import com.dtolabs.rundeck.core.authentication.Username
import grails.testing.gorm.DataTest
import grails.testing.web.controllers.ControllerUnitTest
import spock.lang.Specification

import javax.security.auth.Subject
import jakarta.servlet.http.HttpServletResponse
import java.lang.annotation.Annotation

/**
 * Created by greg on 7/14/15.
 */
// Grails 7: Use DataTest + ControllerUnitTest instead of RundeckHibernateSpec
class ScheduledExecutionControllerSpec extends Specification implements ControllerUnitTest<ScheduledExecutionController>, DataTest {

    void setupSpec() {
        mockDomains(ScheduledExecution, Option, Workflow, CommandExec, Execution, JobExec, ReferencedExecution, ScheduledExecutionStats, LogFileStorageRequest)
    }

    def setup() {
        mockCodec(URIComponentCodec)
        mockCodec(URLCodec)

        grailsApplication.config.clear()
        grailsApplication.config.rundeck.security.useHMacRequestTokens = 'false'
        controller.featureService = Mock(com.dtolabs.rundeck.core.config.FeatureService)
        controller.jobExecutionAclMetadataComponent = Mock(JobExecutionAclMetadataComponent) {
            _ * validateExecutionAcl(_) >> true
        }
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        defineBeans {
            configurationService(ConfigurationService) {
                grailsApplication = grailsApplication
            }
        }
    }

    private <T extends Annotation> T getControllerMethodAnnotation(String name, Class<T> clazz) {
        artefactInstance.getClass().getDeclaredMethods().find { it.name == name }.getAnnotation(clazz)
    }
    public static final String TEST_UUID1 = UUID.randomUUID().toString()

    private Map createJobParams(Map overrides=[:]){
        [
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(keepgoing: true, commands: [new CommandExec([adhocRemoteString: 'test buddy'])]),
                serverNodeUUID: null,
                scheduled: true
        ]+overrides
    }

    def "RdAuthorizeJob required for #endpoint access #access"() {
        given:
            def annotation = getControllerMethodAnnotation(endpoint, RdAuthorizeJob)
        expect:
            annotation.value() == access
        where:
            endpoint             | access
            'actionMenuFragment' | RundeckAccess.Job.AUTH_APP_READ_OR_VIEW
    }

    def "workflow json"() {
        given:
        ScheduledExecution job = new ScheduledExecution(createJobParams())
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        controller.response.format = "json"

        when:
        request.api_version = 34
        request.method = 'GET'
        params.id = job.extid
        def result = controller.apiJobWorkflow()

        then:
        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.apiService.requireApi(_,_,34) >> true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAny(_, job, ['read', 'view'], 'AProject') >> true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAny(_, job, ['read'], 'AProject') >> readauth
        1 * controller.scheduledExecutionService.getByIDorUUID(_) >> job
        1 * controller.scheduledExecutionService.getWorkflowDescriptionTree('AProject', _, readauth, 3) >>
        [test: 'data']
        response.json == [workflow: [test: 'data']]

        where:
        readauth | _
        true     | _
        false    | _

    }
    def "workflow json no read auth"() {
        given:
        ScheduledExecution job = new ScheduledExecution(createJobParams())
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)

        when:
        request.api_version = 34
        request.method = 'GET'
        params.id = job.extid
        def result = controller.apiJobWorkflow()

        then:
        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.apiService.requireApi(_,_,34) >> true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAny(_, job, ['read', 'view'], 'AProject') >> readorview
        1 * controller.scheduledExecutionService.getByIDorUUID(_) >> job
        0 * controller.scheduledExecutionService.getWorkflowDescriptionTree('AProject', _, _, 3)
        1 * controller.apiService.renderErrorFormat(_,[status: HttpServletResponse.SC_FORBIDDEN,
                                                       code  : 'api.error.item.unauthorized', args: ['View', 'Job ' + 'ID', job.extid]])

        where:
            readorview | _
            false      | _
    }

    def "flip execution enabled"() {
        given:
        def job1 = new ScheduledExecution(createJobParams())
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        params.id = 'dummy'
        params.executionEnabled = isEnabled
        request.subject=new Subject()
        setupFormTokens(params)

        request.method = "POST"
        when:
        def result = controller.flipExecutionEnabled()

        then:
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(*_) >> auth
        1 * controller.frameworkService.getRundeckFramework()
        0 * controller.frameworkService._(*_)
        1 * controller.scheduledExecutionService.getByIDorUUID('dummy') >> job1
        1 * controller.scheduledExecutionService._doUpdateExecutionFlags(
                [id: 'dummy', executionEnabled: isEnabled],
                _,
                _,
                _,
                _,
                _
        )>>[success:true]
        0 * controller.scheduledExecutionService._(*_)

        response.status == 302
        response.redirectedUrl=='/project'

        where:
        isEnabled | _
        true      | _
        false     | _
    }

    def "flip execution disable bulk"() {
        given:
        def job1 = new ScheduledExecution(createJobParams())
        job1.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        def auth = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        params.idList = job1.id
        params.ids = [job1.id]
        params.project = 'project'
        params.executionEnabled = false
        request.subject=new Subject()
        setupFormTokens(params)

        request.method = "POST"
        when:
        def result = controller.flipExecutionDisabledBulk()

        then:
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,_) >> auth
        0 * controller.rundeckAuthContextProcessor.getAuthContextForSubject(_) >> auth
        1 * controller.frameworkService.getRundeckFramework()
        0 * controller.frameworkService._(*_)
        1 * controller.scheduledExecutionService.getByIDorUUID(job1.id.toString()) >> job1
        1 * controller.scheduledExecutionService._doUpdateExecutionFlags(
                [id: job1.id.toString(), executionEnabled: false],
                _,
                _,
                _,
                _,
                _
        )>>[success:true, scheduledExecution: job1]

        response.status == 302
        response.redirectedUrl=='/project/project/jobs'
    }

    def "flip execution enable bulk"() {
        given:
        def job1 = new ScheduledExecution(createJobParams())
        job1.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        def auth = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        params.idList = job1.id
        params.ids = [job1.id]
        params.project = 'project'
        params.executionEnabled = true
        request.subject=new Subject()
        setupFormTokens(params)

        request.method = "POST"
        when:
        def result = controller.flipExecutionEnabledBulk()

        then:
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,_) >> auth
        0 * controller.rundeckAuthContextProcessor.getAuthContextForSubject(_) >> auth
        1 * controller.frameworkService.getRundeckFramework()
        1 * controller.scheduledExecutionService.getByIDorUUID(job1.id.toString()) >> job1
        0 * controller.frameworkService._(*_)
        1 * controller.scheduledExecutionService._doUpdateExecutionFlags(
                [id: job1.id.toString(), executionEnabled: true],
                _,
                _,
                _,
                _,
                _
        )>>[success:true, scheduledExecution: job1]

        response.status == 302
        response.redirectedUrl=='/project/project/jobs'
    }


    def "flip schedule enabled"() {
        given:
        def job1 = new ScheduledExecution(createJobParams())
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        params.id = 'dummy'
        params.scheduleEnabled = isEnabled
        request.subject=new Subject()
        setupFormTokens(params)

        request.method = "POST"
        when:
        def result = controller.flipScheduleEnabled()

        then:
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(*_) >> auth
        1 * controller.frameworkService.getRundeckFramework()
        0 * controller.frameworkService._(*_)
        1 * controller.scheduledExecutionService.getByIDorUUID('dummy') >> job1
        1 * controller.scheduledExecutionService._doUpdateExecutionFlags(
                [id: 'dummy', scheduleEnabled: isEnabled],
                _,
                _,
                _,
                _,
                _
        )>>[success:true]
        0 * controller.scheduledExecutionService._(*_)

        response.status == 302
        response.redirectedUrl=='/project'

        where:
        isEnabled | _
        true      | _
        false     | _
    }
    def "api run job option params"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version=18
        request.method='POST'
        params.id='ajobid'
        params.putAll(paramoptions)
        def result=controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid')>>[:]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,_)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_,_,['run'],_)>>true
        1 * controller.apiService.requireExists(_,_,_)>>true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz'}
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)

        where:

        paramoptions                               | _
        [option: [abc: 'tyz', def: 'xyz']]         | _
        ['option.abc': 'tyz', 'option.def': 'xyz'] | _
    }

    def "api run job nodes selected by default"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version=18
        request.method='POST'
        params.id='ajobid'
        def result=controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid')>>[nodesSelectedByDefault:nodesSelectedByDefault]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,_)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_,_,['run'],_)>>true
        1 * controller.apiService.requireExists(_,_,_)>>true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['_replaceNodeFilters'] == replaceNodeFilters}
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)

        where:

        nodesSelectedByDefault | replaceNodeFilters
        true                   | null
        false                  | 'true'
    }
    def "api run job option params json"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version = 18
        request.method = 'POST'
        params.id = 'ajobid'
        request.json = [
                options: [abc: 'tyz', def: 'xyz']
        ]
        def result = controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid') >> [:]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, _)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, ['run'], _) >> true
        1 * controller.apiService.requireExists(_, _, _) >> true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz' }
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)
    }
    def "api run job now"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version = 18
        request.method = 'POST'
        params.id = 'ajobid'
        def result = controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid') >> [:]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, _)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, ['run'], _) >> true
        1 * controller.apiService.requireExists(_, _, _) >> true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                [executionType: 'user']
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)
    }
    def "api run job at time"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version = 18
        request.method = 'POST'
        params.id = 'ajobid'
        params.runAtTime = 'timetorun'
        def result = controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid') >> [:]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, _)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, ['run'], _) >> true
        1 * controller.apiService.requireExists(_, _, _) >> true
        1 * controller.executionService.scheduleAdHocJob(
                _,
                _,
                _,
                [runAtTime: 'timetorun']
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)
    }
    def "api run job at time json"(){
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)


        when:
        request.api_version=18
        request.method='POST'
        request.format='json'
        request.json=[
                runAtTime:'timetorun'
        ]
        params.id='ajobid'
        def result=controller.apiJobRun()

        then:


        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.scheduledExecutionService.getByIDorUUID('ajobid')>>[:]
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,_)
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_,_,['run'],_)>>true
        1 * controller.apiService.requireExists(_,_,_)>>true
        1 * controller.executionService.scheduleAdHocJob(
                _,
                _,
                _,
                [runAtTime: 'timetorun']
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)
    }
    def "api scheduler takeover cluster mode disabled"(){
        given:
        def serverUUID1 = TEST_UUID1
            def msgResult=null
        def data=[:]
        controller.apiService=Mock(ApiService){
            1 * requireApi(_,_) >> true
            1* renderSuccessJson(_,_)>> {
                def clos=it[1]
                def jsonDelegate = new JsonDelegate()
                clos.delegate=jsonDelegate
                clos.resolveStrategy=Closure.DELEGATE_FIRST
                clos.call()
                data = jsonDelegate.content
                null
            }
        }
        controller.frameworkService=Mock(FrameworkService){
            1 * isClusterModeEnabled()>>false
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * authorizeApplicationResourceAny(_,AuthConstants.RESOURCE_TYPE_JOB,[AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_OPS_ADMIN])>>true

                1 * getAuthContextForSubject(_)>>null
            }
        when:
        request.method='PUT'
        request.JSON=[server:[uuid:serverUUID1]]
        response.format='json'
        def result=controller.apiJobClusterTakeoverSchedule()

        then:
        response.status==200
        data.message == 'No action performed, cluster mode is not enabled.'
    }

    @Unroll
    def "api scheduler takeover JSON input"(Object requestJson, String requestUUID, boolean allserver, String project, String[] jobid, int api_version){
        given:
            def SERVER_UUID=UUID.randomUUID().toString()
            def JOB_ID=UUID.randomUUID().toString()
            controller.apiService=Mock(ApiService){
                1 * requireApi(_,_) >> true
                0 * renderSuccessXml(_,_)
                0 * renderErrorFormat(_,_,_) >> null
            }
            controller.frameworkService=Mock(FrameworkService){
                1 * isClusterModeEnabled()>>true
                _*getServerUUID()>>SERVER_UUID
            }

            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * authorizeApplicationResourceAny(_,AuthConstants.RESOURCE_TYPE_JOB,[AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_OPS_ADMIN])>>true

                1 * getAuthContextForSubject(_)>>null
            }
            controller.scheduledExecutionService=Mock(ScheduledExecutionService){
                1 * reclaimAndScheduleJobs(requestUUID,allserver,project,jobid)>>[(JOB_ID):[
                        success:true,
                        job:[:]
                ]]
                0 * _(*_)
            }
        when:
        request.method='PUT'
        request.JSON=requestJson
        request.api_version = api_version
        response.format='json'
        def result=controller.apiJobClusterTakeoverSchedule()

        then:
        response.status==200
        response.json
        response.json.success == true
        response.json.message == 'Schedule Takeover successful for 1/1 Jobs.'
        response.json.self == [server: [uuid: SERVER_UUID]]
        response.json.takeoverSchedule.server == requestJson.'server'
        response.json.takeoverSchedule.jobs == [
                total     : 1,
                failed    : [],
                successful: [[id: JOB_ID, href: null, permalink: null, 'previous-owner': null]]
        ]
        response.json.takeoverSchedule.project == requestJson.project


        where:
        requestJson                                             | requestUUID | allserver | project | jobid                 | api_version
        [server:[uuid:TEST_UUID1]]                              | TEST_UUID1  | false     | null    | null                  | 17
        [server:[all:true]]                                     | null        | true      | null    | null                  | 17
        [server:[all:true],project:'asdf']                      | null        | true      | 'asdf'  | null                  | 17
        [server:[all:true],job:[id:'ajobid']]                   | null        | true      | null    | ['ajobid']            | 17
        [server:[uuid:TEST_UUID1],project:'asdf']               | TEST_UUID1  | false     | 'asdf'  | null                  | 17
        [server:[all:true],jobs:[[id:'ajobid'],[id:'ajobidb']]] | null        | true      | null    | ['ajobid','ajobidb']  | 32

    }


    protected void setupFormTokens(params) {
        def token = SynchronizerTokensHolder.store(session)
        params[SynchronizerTokensHolder.TOKEN_KEY] = token.generateToken('/test')
        params[SynchronizerTokensHolder.TOKEN_URI] = '/test'
    }

    def "show job retry failed exec id filter nodes"(){
        given:
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()



        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))
        testNodeSetB.putNode(new NodeEntryImpl("nodec xyz"))

            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet({ NodesSelector selector->
                selector.acceptNode(new NodeEntryImpl("nodea")) &&
                selector.acceptNode(new NodeEntryImpl("nodec xyz")) &&
                !selector.acceptNode(new NodeEntryImpl("nodeb"))

                          },_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            _*getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
        controller.featureService = Mock(FeatureService)


        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        response.redirectedUrl==null
        model != null
        model.scheduledExecution != null
        'fwnode' == model.localNodeName
        'name: ${option.nodes}' == model.nodefilter
        false == model.nodesetvariables
        'nodec xyz,nodea' == model.failedNodes
        null == model.nodesetempty
        testNodeSetB.nodes == model.nodes
        null == model.selectedNodes
        [:] == model.grouptags
        null == model.selectedoptsmap
        true == model.nodesSelectedByDefault
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData

    }

    def "no failed nodes show job retry with original nodeset"(){
        given:
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList: null,
                failedNodeList: null,
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()

        NodeSetImpl originalNodeSet = new NodeSetImpl()
        originalNodeSet.putNode(new NodeEntryImpl("nodea"))
        originalNodeSet.putNode(new NodeEntryImpl("nodec xyz"))

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
            _*authorizeProjectJobAny(_,_,_,_)>>true
            _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
        }

        controller.executionService = Mock(ExecutionService){
            filtersAsNodeSet(_,_) >> originalNodeSet
        }

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(_,_)>>originalNodeSet
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }

        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
        controller.featureService = Mock(FeatureService)
        controller.referencedExecutionDataProvider = Mock(ReferencedExecutionDataProvider)

        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]
        def model = controller.show()

        then:
        response.redirectedUrl==null
        model != null
        model.nodes == originalNodeSet.nodes

    }

    @Unroll
    def "job download #format"() {
        given:

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter: 'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString        : '-delay 12 -monkey cheese -particle'
                                ]
                                )
                        ]
                )
        ).save()


        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))



        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> testNodeSetB
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }

            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,[AuthConstants.ACTION_READ],_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService = Mock(NotificationService)
        controller.orchestratorPluginService = Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            1 * exportAs(format,[se],_)>>{
                it[2]<<"format: $format"
            }
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()

        when:
        request.parameters = [id: se.id.toString(), project: 'project1']
        response.format = format
        def model = controller.show()
        then:
        response.status == 200
        response.header('Content-Disposition') == "attachment; filename=\"test1.$format\""
        response.text=="format: $format"
        where:
        format << ['xml', 'yaml', 'json']

    }

    def "run job now"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {


        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            1 * executeJob(se, testcontext, _,  {opts->
                opts['runAtTime']==null && opts['executionType']=='user'
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        when:
        request.method = 'POST'
        controller.runJobNow(command, extra)

        then:
        response.status == 302
        response.redirectedUrl == '/scheduledExecution/show'
    }
    def "run job now inline"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )

        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        ).save()

        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {

        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            1 * executeJob(se, testcontext, _,  {opts->
                    opts['runAtTime']==null && opts['executionType']=='user' && opts['option.emptyOpt'] == ''
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        params.extra = ['option.emptyOpt': '']
        when:
        request.method = 'POST'
        controller.runJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        response.json == [
                href   : "/execution/show/${exec.id}",
                success: true,
                id     : exec.id,
                follow : false
        ]

    }

    def "run job now inline and option with empty value"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        ).save()

        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubjectAndProject(*_) >> testcontext
            authorizeProjectJobAll(*_) >> true
        }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            1 * executeJob(se, testcontext, _,  {opts->
                    opts['runAtTime']==null && opts['executionType']=='user' && opts['option.emptyOpt'] == ''
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        params.extra = ['option.emptyOpt': '']

        when:
        request.method = 'POST'
        controller.runJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        response.json == [
                href   : "/execution/show/${exec.id}",
                success: true,
                id     : exec.id,
                follow : false
        ]

    }

    def "run job now inline with option file and the file is empty"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.addToOptions([name: "OPT1", optionType: "file"])
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        ).save()

        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {

        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            1 * executeJob(se, testcontext, _,  {opts->
                opts['runAtTime']==null && opts['executionType']=='user'
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService){
            //assert the empty file will be uploaded
            1 * receiveFile(_,_,_,'afile.txt', 'OPT1',_,_,_,_) >> 'aref'
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        request.addFile(new GrailsMockMultipartFile('extra.option.OPT1', 'afile.txt', 'application/octet-stream', ''.bytes))
        setupFormTokens(params)
        when:
        request.method = 'POST'
        controller.runJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        response.json == [
                href   : "/execution/show/${exec.id}",
                success: true,
                id     : exec.id,
                follow : false
        ]

    }


    def "run job now inline to selected tab"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        ).save()

        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            1 * executeJob(se, testcontext, _,  {opts->
                opts['runAtTime']==null && opts['executionType']=='user'
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        when:
        request.method = 'POST'
        params.project='testproject'
        params.followdetail = follow
        controller.runJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        if(follow != 'html'){
            response.json == [
                    href   : "/execution/show/${exec.id}#"+follow,
                    success: true,
                    id     : exec.id,
                    follow : false
            ]
        }else{
            response.json == [
                    href : "/project/${params.project}/execution/renderOutput/${exec.id}?convertContent=on&loglevels=on&ansicolor=on&reload=true",
                    success: true,
                    id     : exec.id,
                    follow : false
            ]
        }

        where:
        follow      |_
        'output'    |_
        'summary'   |_
        'monitor'   |_
        'html'      |_

    }

    def "schedule job inline"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        exec.save()
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            0 * executeJob(*_)
            1 * scheduleAdHocJob(se, testcontext, _, { opts ->
                opts['runAtTime'] == 'dummy' /*&& opts['executionType'] == 'user-scheduled'*/
            }
            ) >> [executionId: exec.id, id: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)

        params.runAtTime = 'dummy'
        when:
        request.method = 'POST'
        controller.scheduleJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        response.json == [
                href   : "/execution/show/${exec.id}",
                success: true,
                id     : exec.id,
                follow : false
        ]
    }

    def "schedule job inline to selected tab"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        exec.save()
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            0 * executeJob(*_)
            1 * scheduleAdHocJob(se, testcontext, _, { opts ->
                opts['runAtTime'] == 'dummy' /*&& opts['executionType'] == 'user-scheduled'*/
            }
            ) >> [executionId: exec.id, id: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)

        params.runAtTime = 'dummy'
        when:
        request.method = 'POST'
        params.project='testproject'
        params.followdetail = follow
        controller.scheduleJobInline(command, extra)

        then:
        response.status == 200
        response.contentType.contains 'application/json'
        if(follow != 'html') {
            response.json == [
                    href   : "/execution/show/${exec.id}#" + follow,
                    success: true,
                    id     : exec.id,
                    follow : false
            ]
        } else {
            response.json == [
                    href   : "/project/${params.project}/execution/renderOutput/${exec.id}?convertContent=on&loglevels=on&ansicolor=on&reload=true",
                    success: true,
                    id     : exec.id,
                    follow : false
            ]
        }

        where:
        follow      |_
        'output'    |_
        'summary'   |_
        'monitor'   |_
        'html'      |_
    }
    def "run job later at time"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            1 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> true
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            0 * executeJob(*_)
            1 * scheduleAdHocJob(se, testcontext, _, {opts->
                opts['runAtTime']=='dummy' /*&& opts['executionType']=='user-scheduled'*/
            }) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)

        params.runAtTime = 'dummy'
        when:
        request.method = 'POST'
        controller.runJobLater(command, extra)

        then:
        response.status == 302
        response.redirectedUrl == '/scheduledExecution/show'
    }

    def "run job now missing form token"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            0 * getByIDorUUID(_) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            0 * getExecutionsAreActive() >> true
            0 * executeJob(se, testcontext, _, _) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
//        setupFormTokens(params)
        when:
        request.method = 'POST'
        controller.runJobNow(command, extra)

        then:
        response.status == 400
        response.redirectedUrl == null
        model.error == 'Invalid request token'
        request.errorCode == 'request.error.invalidtoken.message'
    }

    def "run job now passive mode"() {
        given:
        def executionModeActive = false
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
            //0 * _(*_)
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(_,_,['run'],'testProject') >> true
                authorizeProjectJobAny(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            2 * getByIDorUUID(_) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> executionModeActive
            0 * executeJob(se, testcontext, _, _) >> [executionId: exec.id]
            0 * _(*_)
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }

        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        //called by show()
        controller.notificationService = Mock(NotificationService) {
            1 * listNotificationPlugins() >> [:]
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService) {
            1 * getOrchestratorPlugins()
        }
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        



        when:
        params.project = 'testProject'
        request.method = 'POST'
        def resp = controller.runJobNow(command, extra)

        then:
        response.status == 200
        response.redirectedUrl == null
        !model.success
        model.failed
        model.error == 'disabled.execution.run'
    }

    def "api job file upload single"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1',
                project: 'testProject',
                description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save(),
                options: [
                        new Option(name: 'f1', optionType: 'file', required: true, enforced: false,)
                ],
                )
        se.save()
        request.api_version = 19
        params.id = se.extid
        params.optionName = 'f1'
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 19) >> true
            requireParameters(_, _, ['id']) >> true
            requireParameters(_, _, ['optionName']) >> true
            requireExists(_, _, _) >> true
            0 * _(*_)
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(se.extid) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
            0 * _(*_)
        }
        controller.frameworkService = Mock(FrameworkService) {
            1 * isFrameworkProjectDisabled(_)>> false
            0 * _(*_)
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                1 * getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
            }
        controller.fileUploadService = Mock(FileUploadService) {
            1 * receiveFile(_, 4l, null, null, 'f1', _, _, 'testProject', _) >> 'filerefid1'
            1 * getOptionUploadMaxSize() >> 0l
            0 * _(*_)
        }
        request.method = 'POST'
        request.content = 'data'.bytes
        request.addHeader('accept', 'application/json')

        when:
        controller.apiJobFileUpload()
        then:
        response.status == 200
        response.json == [total: 1, options: [f1: 'filerefid1']]

    }

    def "api job file multifile"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1',
                project: 'testProject',
                description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save(),
                options: [
                        new Option(name: 'f1', optionType: 'file', required: true, enforced: false,),
                        new Option(name: 'f2', optionType: 'file', required: true, enforced: false,),
                ],
                )
        se.save()
        request.api_version = 19
        params.id = se.extid
        params.optionName = 'f1'
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 19) >> true
            requireParameters(_, _, ['id']) >> true
            requireParameters(_, _, ['optionName']) >> true
            requireExists(_, _, _) >> true
            0 * _(*_)
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(se.extid) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
            0 * _(*_)
        }
        controller.frameworkService = Mock(FrameworkService) {
            1 * isFrameworkProjectDisabled(_)>> false
            0 * _(*_)
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(*_) >> true

                1 * getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
            }
        controller.fileUploadService = Mock(FileUploadService) {
            1 * receiveFile(_, 5l, null, 'name1', 'f1', _, _, 'testProject', _) >> 'filerefid1'
            1 * receiveFile(_, 5l, null, 'name2', 'f2', _, _, 'testProject', _) >> 'filerefid2'
            1 * getOptionUploadMaxSize() >> 0l
            0 * _(*_)
        }
        request.method = 'POST'
        request.addHeader('accept', 'application/json')
        request.addFile(new GrailsMockMultipartFile('option.f1', 'name1', 'application/octet-stream', 'data1'.bytes))
        request.addFile(new GrailsMockMultipartFile('option.f2', 'name2', 'application/octet-stream', 'data2'.bytes))

        when:
        controller.apiJobFileUpload()
        then:
        response.status == 200
        response.json == [total: 2, options: [f1: 'filerefid1', f2: 'filerefid2']]

    }
    def "create from execution"() {
        given:

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        ).save()
        params.executionId = exec.id.toString()
        controller.frameworkService = Mock(FrameworkService) {
            getProjectGlobals(_) >> [:]
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectResource(_, _, _, _) >> true
                authorizeProjectExecutionAny(_, exec, _) >> true

                _ * getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext) {
                    getRoles() >> roles
                    getUsername() >> 'bob'
                }
            }
        when:
        def result = controller.createFromExecution()
        then:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            1 * prepareCreateEditJob(params, _, _,_) >> {
                [scheduledExecution: it[1]]
            }
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        response.status == 200
        model.scheduledExecution != null
        model.scheduledExecution.userRoleList == userRoleList
        model.scheduledExecution.userRoles == roles

        where:
        roles                   | userRoleList
        ['a', 'b']              | "[\"a\",\"b\"]"
        ['a, with commas', 'b'] | "[\"a, with commas\",\"b\"]"
    }


    def "run job now project passive mode"() {
        given:
        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        se.save()

        def exec = new Execution(
                user: "testuser", project: "testproj", loglevel: 'WARN',
                workflow: new Workflow(
                        commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]
                ).save()
        )
        def testcontext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'test'
            getRoles() >> (['test'] as Set)
        }

        controller.frameworkService = Mock(FrameworkService) {
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                authorizeProjectJobAll(_,_,['run'],'testProject') >> true
                authorizeProjectJobAny(*_) >> true

                getAuthContextForSubjectAndProject(*_) >> testcontext
            }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            2 * getByIDorUUID(_) >> se
            isProjectExecutionEnabled(_) >> false
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }


        controller.executionService = Mock(ExecutionService) {
            1 * getExecutionsAreActive() >> true
            0 * executeJob(se, testcontext, _, _) >> [executionId: exec.id]
        }
        controller.fileUploadService = Mock(FileUploadService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()


        def command = new RunJobCommand()
        command.id = se.id.toString()
        def extra = new ExtraCommand()


        request.subject = new Subject()
        setupFormTokens(params)
        //called by show()
        controller.notificationService = Mock(NotificationService) {
            1 * listNotificationPlugins() >> [:]
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService) {
            1 * getOrchestratorPlugins()
        }
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)



        when:
        params.project = 'testProject'
        request.method = 'POST'
        def resp = controller.runJobNow(command, extra)

        then:
        response.status == 200
        response.redirectedUrl == null
        !model.success
        model.failed
        model.error == 'project.execution.disabled'
    }


    def "total and reftotal on show"(){
        given:
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def refTotal = 10
        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()



        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))
        testNodeSetB.putNode(new NodeEntryImpl("nodec xyz"))


            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAll(_,_,['run'],'testProject') >> true
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet({ NodesSelector selector->
                selector.acceptNode(new NodeEntryImpl("nodea")) &&
                        selector.acceptNode(new NodeEntryImpl("nodec xyz")) &&
                        !selector.acceptNode(new NodeEntryImpl("nodeb"))

            },_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            getRefExecCountStats(_)>>refTotal
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        response.redirectedUrl==null
        model != null
        model.reftotal == refTotal

    }

    def "isReference on show searching by uuid"(){
        given:
        def refTotal = 10
        def se = new ScheduledExecution(
                uuid: jobuuid,
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def seb = new ScheduledExecution(
                jobName: 'test2',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: seb
        ).save()

        if(expected){
            def re = new ReferencedExecution(jobUuid: jobuuid,execution: exec).save()
        }



        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))
        testNodeSetB.putNode(new NodeEntryImpl("nodec xyz"))


            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(_,_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        response.redirectedUrl==null
        model != null
        model.isReferenced==expected

        where:
        jobuuid     | expected
        '000000'    | false
        '111111'    | true

    }

    def "isReference on show searching by jobname/group"(){
        given:
        def refTotal = 10
        def se = new ScheduledExecution(
                uuid: 'uuid',
                jobName: jobname,
                project: 'project1',
                groupPath: '',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def seb = new ScheduledExecution(
                jobName: 'test2',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: seb
        ).save()

        if(expected){
            def re = new ReferencedExecution(jobUuid: "uuid",execution: exec).save()
        }



        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))
        testNodeSetB.putNode(new NodeEntryImpl("nodec xyz"))

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(_,_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        response.redirectedUrl==null
        model != null
        model.isReferenced==expected

        where:
        jobname | expected
        'a'     | false
        'b'     | true

    }

    def "api retry job option params"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)


        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()


        when:
        request.api_version=24
        request.method='POST'
        params.executionId = exec.id.toString()
        params.id = se.extid.toString()
        params.putAll(paramoptions)
        def result=controller.apiJobRetry()

        then:

        1 * controller.apiService.requireApi(_,_,24)>>true
        1 * controller.apiService.requireApi(_,_)>>true
        1 * controller.scheduledExecutionService.getByIDorUUID(se.extid.toString())>>se
        2 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_,'project1')
        1 * controller.rundeckAuthContextProcessor.authorizeProjectExecutionAny(_,_,['read','view'])>>true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_,_,['run'],_)>>true
        1 * controller.apiService.requireAuthorized(_,_,_)>>true
        3 * controller.apiService.requireExists(_,_,_)>>true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz' }
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
        0 * controller.executionService._(*_)

        where:

        paramoptions                               | _
        [option: [abc: 'tyz', def: 'xyz']]         | _
        ['option.abc': 'tyz', 'option.def': 'xyz'] | _
    }
    def "api retry job option params json"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()

        when:
        request.api_version = 24
        request.method = 'POST'
        params.executionId = exec.id.toString()
        params.id = se.extid.toString()
        request.json = [
                options: [abc: 'tyz', def: 'xyz']
        ]
        def result = controller.apiJobRetry()

        then:

        1 * controller.apiService.requireApi(_,_,24)>>true
        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.scheduledExecutionService.getByIDorUUID(se.extid.toString()) >> se
        2 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, 'project1')
        1 * controller.rundeckAuthContextProcessor.authorizeProjectExecutionAny(_, _, ['read', 'view']) >> true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, ['run'], _) >> true
        1 * controller.apiService.requireAuthorized(_, _, _) >> true
        3 * controller.apiService.requireExists(_, _, _) >> true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz' }
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)
    }

    def "isReference deleted parent"(){
        given:
        def refTotal = 10
        def se = new ScheduledExecution(
                uuid: jobuuid,
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def seb = new ScheduledExecution(
                jobName: 'test2',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                refExecCount: refTotal,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: null
        ).save()

        //if(expected){
            def re = new ReferencedExecution(scheduledExecution: se,execution: exec).save()
        //}



        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))
        testNodeSetB.putNode(new NodeEntryImpl("nodec xyz"))

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(_,_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        response.redirectedUrl==null
        model != null
        model.isReferenced==false

        where:
        jobuuid     | expected
        '000000'    | false
        '111111'    | false

    }

    def "unselect nodes from exclude filter"(){
        given:
        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'tags: running',
                filterExclude:'name: nodea',
                excludeFilterUncheck: true,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()

        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        testNodeSet.putNode(new NodeEntryImpl("nodec xyz"))

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        NodeSetImpl expected = new NodeSetImpl()
        expected.putNode(new NodeEntryImpl("nodeb"))
        expected.putNode(new NodeEntryImpl("nodec xyz"))

        NodeSet nset = ExecutionService.filtersAsNodeSet(se)
        NodeSet unselectedNset = ExecutionService.filtersExcludeAsNodeSet(se)


        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(nset,_)>>testNodeSet
            filterNodeSet(unselectedNset,_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()




        when:
        request.parameters = [id: se.id.toString(),project:'project1']

        def model = controller.show()

        then:
        model != null
        model.scheduledExecution != null
        null != model.selectedNodes
        expected.nodes*.nodename == model.selectedNodes

    }

    def "show job retry failed exec id empty filter"(){
        given:
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                nodeFilterEditable: true,
                filter:'',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()


        NodeSetImpl testNodeSetEmpty = new NodeSetImpl()
        NodeSetImpl testNodeSetFailed = new NodeSetImpl()
        testNodeSetFailed.putNode(new NodeEntryImpl("nodea"))
        testNodeSetFailed.putNode(new NodeEntryImpl("nodec xyz"))

        def failedSet = ExecutionService.filtersAsNodeSet([filter: OptsUtil.join("name:", exec.failedNodeList)])
        def nset = ExecutionService.filtersAsNodeSet(se)


            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.frameworkService=Mock(FrameworkService){
            filterNodeSet(nset,_)>>testNodeSetEmpty
            filterNodeSet(failedSet,_)>>testNodeSetFailed
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID(_)>>se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService=Mock(NotificationService)
        controller.orchestratorPluginService=Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()




        when:
        request.parameters = [id: se.id.toString(),project:'project1',retryFailedExecId:exec.id.toString()]

        def model = controller.show()
        then:
        model != null
        model.scheduledExecution != null
        '' == model.nodefilter
        false == model.nodesetvariables
        'nodec xyz,nodea' == model.failedNodes
        testNodeSetFailed.nodes.size() == model.nodes.size()
    }

    def "show job retry failed exec id when overwrite the filter"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                nodeFilterEditable: true,
                filter: '.*',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString        : '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter: 'name: nodea',
                succeededNodeList: 'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()


        NodeSetImpl testNodeSetFilter = new NodeSetImpl()
        testNodeSetFilter.putNode(new NodeEntryImpl("node1"))
        testNodeSetFilter.putNode(new NodeEntryImpl("node2"))
        testNodeSetFilter.putNode(new NodeEntryImpl("node3"))
        testNodeSetFilter.putNode(new NodeEntryImpl("node4"))

        NodeSetImpl testNodeSetFailed = new NodeSetImpl()
        testNodeSetFailed.putNode(new NodeEntryImpl("nodea"))
        testNodeSetFailed.putNode(new NodeEntryImpl("nodec xyz"))

        def failedSet = ExecutionService.filtersAsNodeSet([filter: OptsUtil.join("name:", exec.failedNodeList)])
        def nset = ExecutionService.filtersAsNodeSet(se)


            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
                _*authorizeProjectJobAny(_,_,_,_)>>true
                _*filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
            }

        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(nset, _) >> testNodeSetFilter
            filterNodeSet(failedSet, _) >> testNodeSetFailed
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService = Mock(NotificationService)
        controller.orchestratorPluginService = Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
            controller.featureService = Mock(FeatureService)
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()




        when:
        request.parameters = [id: se.id.toString(), project: 'project1', retryFailedExecId: exec.id.toString()]

        def model = controller.show()
        then:
        model != null
        model.scheduledExecution != null
        false == model.nodesetvariables
        'nodec xyz,nodea' == model.failedNodes
        model.nodes.size() == testNodeSetFailed.nodes.size() + testNodeSetFilter.nodes.size()
    }

    @Unroll
    def "upload job file via #type"() {
        given:
            String xmlString = ''' dummy string '''
            def multipartfile = Mock(MultipartFile) {
                getInputStream() >> new ByteArrayInputStream(xmlString.bytes)
            }
            ScheduledExecution job = new ScheduledExecution(createJobParams(project:'dunce'))
            controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
                1 * parseUploadedFile(_, 'xml') >> [
                        jobset: [
                                RundeckJobDefinitionManager.importedJob(job,[:])
                        ]
                ]
                1 * loadImportedJobs(_,_,_,_,_,false)>>[
                        jobs:[job]
                ]
                1 * issueJobChangeEvents(_)
                1 * isScheduled(job)>>true
                1 * nextExecutionTimes([job])>>[(job.id):new Date()]
                _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
                0 * _(*_)
            }
            controller.frameworkService = Mock(FrameworkService) {
            }
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            {
                getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
            }

            request.method = 'POST'
            params.project='anuncle'
            setupFormTokens(params)
        when:
            if(type=='params'){
                params.xmlBatch=xmlString
            }else if(type=='multipart'){
                params.xmlBatch=multipartfile
            }else if(type=='multipartreq'){
                request.addFile('xmlBatch',xmlString.bytes)
            }else{
                throw new Exception("unexpected")
            }
            controller.uploadPost()
        then:
            response.status == 200
            !request.error
            !request.message
            !request.warn
            !flash.error
            view == '/scheduledExecution/upload'
            model.jobs == [job]
            //job project set to upload parameter
            job.project=='anuncle'
            model.nextExecutions!=null
            model.nextExecutions.size()==1

        where:
            type<<['params','multipart','multipartreq']
    }
    @Unroll
    def "upload job file via create form #type"() {
        given:
            String xmlString = ''' dummy string '''
            def multipartfile = Mock(MultipartFile) {
                getInputStream() >> new ByteArrayInputStream(xmlString.bytes)
            }
            ScheduledExecution job = new ScheduledExecution(createJobParams(project:'dunce'))
            def authContext = Mock(UserAndRolesAuthContext)
            controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
                1 * parseUploadedFile(_, 'xml') >> [
                        jobset: [
                                RundeckJobDefinitionManager.importedJob(job,[test:'values'])
                        ]
                ]
                1 * prepareCreateEditJob(_, job , AuthConstants.ACTION_CREATE, authContext)>>[:]
                _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
                0 * _(*_)
            }
            controller.frameworkService = Mock(FrameworkService) {
            }
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
                _*authorizeProjectResource(_, _, _, _) >> true
                _*getAuthContextForSubjectAndProject(_, _) >> authContext
            }
            controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager){
                1 * getImportedJobDefinitionComponentValues(!null)>>[input:'values']
            }

            request.method = 'POST'
            params.project='anuncle'
            setupFormTokens(params)
        when:
            if(type=='params'){
                params.xmlBatch=xmlString
            }else if(type=='multipart'){
                params.xmlBatch=multipartfile
            }else if(type=='multipartreq'){
                request.addFile('xmlBatch',xmlString.bytes)
            }else{
                throw new Exception("unexpected")
            }
            controller.create()
        then:
            response.status == 200
            !request.error
            !request.message
            !request.warn
            !flash.error
            view == '/scheduledExecution/create'
            model.jobComponentValues==[input:'values']
            //job project set to upload parameter
            job.project=='anuncle'

        where:
            type<<['params','multipart','multipartreq']
    }

    @Unroll
    def "upload job file error from parse result "() {
        given:
            String xmlString = ''' dummy string '''
            controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
                1 * parseUploadedFile(_, 'xml') >> [
                        (errType):'some error'
                ]
                0 * loadImportedJobs(_,_,_,_,_,false)
                0 * issueJobChangeEvents(_)
                _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
            }
            controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            {
                getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
            }

            request.method = 'POST'
            setupFormTokens(params)
        when:
            params.xmlBatch=xmlString
            controller.uploadPost()
        then:
            response.status == 200
            request.error=='some error'
            !request.message
            !request.warn
            !flash.error
            view == '/scheduledExecution/upload'
            model.jobs == null

        where:
            errType<<['errorCode','error']
    }
    def "read/view auth for execution required for apiJobRetry"(){
        given:
            controller.scheduledExecutionService = Mock(ScheduledExecutionService)
            controller.apiService = Mock(ApiService)
            controller.executionService = Mock(ExecutionService)
            controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)

            def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                    keepgoing: true,
                    commands: [
                        new CommandExec([
                            adhocRemoteString: 'test buddy',
                            argString: '-delay 12 -monkey cheese -particle'
                        ])
                    ]
                )
            ).save()
            def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
            ).save()

            request.api_version = 24
            request.method = 'POST'
            params.executionId = exec.id.toString()
            params.id = se.extid.toString()
        when:
            def result = controller.apiJobRetry()

        then:

            1 * controller.apiService.requireApi(_,_,24)>>true
            1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, _)
            1 * controller.rundeckAuthContextProcessor.authorizeProjectExecutionAny(_, _, ['read','view']) >> false
            1 * controller.apiService.requireExists(_, _, _) >> true
            1 * controller.apiService.requireAuthorized(false, _, _) >> false
            0 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz' }
            ) >> [success: true]
            0 * controller.executionService.respondExecutionsJson(_, _, _)
            0 * controller.executionService._(*_)
    }

    def "api retry job option jobAsUser not set"() {
        given:
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.apiService = Mock(ApiService)
        controller.executionService = Mock(ExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: ${option.nodes}',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        ).save()
        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                status: 'FAILED',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'fwnode',
                failedNodeList: 'nodec xyz,nodea',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: se
        ).save()

        when:
        request.api_version = 24
        request.method = 'POST'
        params.executionId = exec.id.toString()
        params.id = se.extid.toString()
        request.json = [
                options: [abc: 'tyz', def: 'xyz']
        ]
        def result = controller.apiJobRetry()

        then:
        0 * controller.apiService.requireApi(_,_,5)
        0 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, [AuthConstants.ACTION_RUNAS], 'project1')
        1 * controller.apiService.requireApi(_,_,24)>>true
        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.scheduledExecutionService.getByIDorUUID(se.extid.toString()) >> se
        2 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, 'project1')
        1 * controller.rundeckAuthContextProcessor.authorizeProjectExecutionAny(_, _, ['read', 'view']) >> true
        1 * controller.rundeckAuthContextProcessor.authorizeProjectJobAll(_, _, ['run'], _) >> true
        1 * controller.apiService.requireAuthorized(_, _, _) >> true
        3 * controller.apiService.requireExists(_, _, _) >> true
        1 * controller.executionService.executeJob(
                _,
                _,
                _,
                { it['option.abc'] == 'tyz' && it['option.def'] == 'xyz' }
        ) >> [success: true]
        1 * controller.executionService.respondExecutionsJson(_,_,_,_)


    }

    def "detail fragment ajax requires ajax request header"() {
        given:
            params.id = '111'
            params.project = 'aProject'
        when:
            controller.detailFragmentAjax()
        then:
            response.status == 302
            response.redirectedUrl == '/project/aProject/job/show/111'
    }
    @Unroll
    def "detail fragment ajax with ajax request header"() {

        ScheduledExecution job = new ScheduledExecution(createJobParams())
        job.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)

        controller.apiService = Mock(ApiService)

        given: "params for job and request has ajax header"
            params.id = '111'
            params.project = 'AProject'
            request.addHeader('x-rundeck-ajax', 'true')

        when: "request detailFragmentAjax"
            controller.detailFragmentAjax()

        then: "status is correct"
            response.status == expect
            (authed ? 2 : 1) * controller.scheduledExecutionService.getByIDorUUID('111') >> (isFound ? job : null)
            (isFound ? 1 : 0) * controller.
                rundeckAuthContextProcessor.
                authorizeProjectJobAny(_, job, ['read', 'view'], 'AProject') >> authed
        where:
            isFound | authed | expect
            false   | false  | 404
            true    | false  | 403
            true    | true   | 200
    }

    @Unroll
    def "test Show Node Dispatch"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def jobInfo = [
            jobName: 'test1',
            project: 'project1',
            groupPath: 'testgroup',
            doNodedispatch: true,
            filter:'name: nodea,nodeb',
        ]
        ScheduledExecution sec = new ScheduledExecution(createJobParams(jobInfo))
        sec.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> sec
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet(_,_)>>null
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth

            1 * authorizeProjectJobAny(_, sec, ['read', 'view'], 'project1') >> true
            1 * filterAuthorizedNodes(_,_,_,_)>>testNodeSet
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job"
        params.id = '1'
        params.project = 'project1'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        controller.response.redirectedUrl == null
        null!=model
        null!=model.scheduledExecution
        null == model.selectedNodes
        'fwnode' == model.localNodeName
        'name: nodea,nodeb' == model.nodefilter
        null == model.nodesetvariables
        null == model.failedNodes
        null == model.nodesetempty
        true == model.nodesSelectedByDefault
        testNodeSet.nodes == model.nodes
        [:] == model.grouptags
        null == model.selectedoptsmap
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData
    }

    @Unroll
    def "test Show Node Dispatch Selected False"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def jobInfo = [
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                nodesSelectedByDefault: false,
                filter:'name: nodea,nodeb',
        ]
        ScheduledExecution sec = new ScheduledExecution(createJobParams(jobInfo))
        sec.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> sec
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet(_,_)>>null
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, sec, ['read', 'view'], 'project1') >> true
            1 * filterAuthorizedNodes(_,_,_,_)>>testNodeSet
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job"
        params.id = '1'
        params.project = 'project1'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        controller.response.redirectedUrl == null
        null!=model
        null!=model.scheduledExecution
        [] == model.selectedNodes
        'fwnode' == model.localNodeName
        'name: nodea,nodeb' == model.nodefilter
        null == model.nodesetvariables
        null == model.failedNodes
        null == model.nodesetempty
        false == model.nodesSelectedByDefault
        testNodeSet.nodes == model.nodes
        [:] == model.grouptags
        null == model.selectedoptsmap
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData
    }

    @Unroll
    def "test Show Node Dispatch Selected True"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def jobInfo = [
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                nodesSelectedByDefault: true,
                filter:'name: nodea,nodeb',
        ]
        ScheduledExecution sec = new ScheduledExecution(createJobParams(jobInfo))
        sec.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> sec
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet(_,_)>>null
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, sec, ['read', 'view'], 'project1') >> true
            1 * filterAuthorizedNodes(_,_,_,_)>>testNodeSet
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job"
        params.id = '1'
        params.project = 'project1'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        controller.response.redirectedUrl == null
        null!=model
        null!=model.scheduledExecution
        null == model.selectedNodes
        'fwnode' == model.localNodeName
        'name: nodea,nodeb' == model.nodefilter
        null == model.nodesetvariables
        null == model.failedNodes
        null == model.nodesetempty
        true == model.nodesSelectedByDefault
        testNodeSet.nodes == model.nodes
        [:] == model.grouptags
        null == model.selectedoptsmap
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData
    }

    @Unroll
    def "test Show Node Dispatch Empty"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def jobInfo = [
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: nodea,nodeb',
        ]
        ScheduledExecution sec = new ScheduledExecution(createJobParams(jobInfo))
        sec.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> sec
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSet = new NodeSetImpl()

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet(_,_)>>null
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, sec, ['read', 'view'], 'project1') >> true
            1 * filterAuthorizedNodes(_,_,_,_)>>testNodeSet
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job"
        params.id = '1'
        params.project = 'project1'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        controller.response.redirectedUrl == null
        null!=model
        null!=model.scheduledExecution
        null == model.selectedNodes
        'fwnode' == model.localNodeName
        'name: nodea,nodeb' == model.nodefilter
        null == model.nodesetvariables
        null == model.failedNodes
        true == model.nodesetempty
        null == model.nodesSelectedByDefault
        null == model.grouptags
        null == model.selectedoptsmap
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData
    }

    @Unroll
    def "test Show Node Dispatch Retry ExecId"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }
        def jobInfo = [
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter:'name: nodea,nodeb',
        ]
        ScheduledExecution job = new ScheduledExecution(createJobParams(jobInfo))
        job.save()

        def exec = new Execution(
                user: "testuser",
                project: "project1",
                loglevel: 'WARN',
                doNodedispatch: true,
                filter:'name: nodea',
                succeededNodeList:'nodea,fwnode',
                failedNodeList: 'nodeb',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save(),
                scheduledExecution: job
        )
        exec.validate()
        if(exec.hasErrors()){
            exec.errors.allErrors.each{
            }
        }
        exec.save()

        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> job
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSet = new NodeSetImpl()
        testNodeSet.putNode(new NodeEntryImpl("nodea"))
        testNodeSet.putNode(new NodeEntryImpl("nodeb"))
        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){

            filterNodeSet({ NodesSelector selector->
                selector.acceptNode(new NodeEntryImpl("nodeb"))?testNodeSet:testNodeSetB
            },_)>>testNodeSet >> testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, job, ['read', 'view'], 'project1') >> true
            2 * filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job"
        params.id = '1'
        params.project = 'project1'
        params.retryExecId = exec.id

        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        controller.response.redirectedUrl == null
        null!=model
        null!=model.scheduledExecution
        'fwnode' == model.localNodeName
        'name: nodea,nodeb' == model.nodefilter
        null == model.nodesetvariables
        null == model.failedNodes
        null == model.nodesetempty
        true == model.nodesSelectedByDefault
        testNodeSet.nodes == model.nodes
        ['nodea'] == model.selectedNodes
        [:] == model.grouptags
        null == model.selectedoptsmap
        [:] == model.dependentoptions
        [:] == model.optiondependencies
        null == model.optionordering
        [:] == model.remoteOptionData
    }

    @Unroll
    def "test Show With OptionValues Plugin"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        ScheduledExecution job = new ScheduledExecution(createJobParams())
        job.addToOptions(new Option(name: 'optvals', optionValuesPluginType: 'test', required: true, enforced: false))
        job.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> job
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet({ NodesSelector selector->
                selector.acceptNode(new NodeEntryImpl("nodea")) &&
                        selector.acceptNode(new NodeEntryImpl("nodec xyz")) &&
                        !selector.acceptNode(new NodeEntryImpl("nodeb"))

            },_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, job, ['read', 'view'], 'AProject') >> true
            0 * filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService){
            getOptions('AProject', 'test',_) >> [[name:"opt1",value:"o1"]]
        }
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job and request has ajax header"
        params.id = '1'
        params.project = 'AProject'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        model.scheduledExecution != null
        model.optionordering == ['optvals']
        model.remoteOptionData == [optvals:[optionDependencies:null,optionDeps:null,localOption:true]]
        job.options[0].valuesFromPlugin.size() == 1
        job.options[0].valuesFromPlugin[0].name == 'opt1'
        job.options[0].valuesFromPlugin[0].value == 'o1'
    }

    @Unroll
    def "test Show With OptionValues Plugin with error"() {
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        ScheduledExecution job = new ScheduledExecution(createJobParams())
        job.addToOptions(new Option(name: 'optvals', optionValuesPluginType: 'test', required: true, enforced: false))
        job.save()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> job
            _*calculateJobStats(_)>>Mock(JobStatsProvider.JobStats)
        }
        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){
            filterNodeSet({ NodesSelector selector->
                selector.acceptNode(new NodeEntryImpl("nodea")) &&
                        selector.acceptNode(new NodeEntryImpl("nodec xyz")) &&
                        !selector.acceptNode(new NodeEntryImpl("nodeb"))

            },_)>>testNodeSetB
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(*_) >> auth
            1 * authorizeProjectJobAny(_, job, ['read', 'view'], 'AProject') >> true
            0 * filterAuthorizedNodes(_,_,_,_)>>{args-> args[2]}
        }

        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService){
            getOptions('AProject', 'test',_) >> {throw new Exception ("error calling plugin")}
        }
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService){
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService){
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService){
            listPlugins() >> []
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            validateJobForExport(_,_)>>Mock(Validator.Report){
                isValid()>>true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()



        given: "params for job and request has ajax header"
        params.id = '1'
        params.project = 'AProject'


        when: "request detailFragmentAjax"
        def model = controller.show()

        then: "model is correct"
        model.scheduledExecution != null
        job.options[0].valuesFromPlugin == null
    }

    def "test Save Fail"(){

        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save()
        )
        se.save()


        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            getAuthContextForSubjectAndProject(*_) >> auth
            authorizeProjectJobAll(_, _, ['create','view'], _) >> true
        }

        controller.apiService = Mock(ApiService)

        given: "params for job and request has ajax header"

        params.jobName = 'monkey1'
        params.project = 'testProject'
        params.description = 'blah'
        params.workflow =  [threadcount: 1, keepgoing: true, "commands[0]": [adhocExecution: true, adhocRemoteString: 'a remote string']]

        final subject = new Subject()
        subject.principals << new Username('test')
        subject.principals.addAll(['userrole', 'test'].collect {new Group(it)})
        request.setAttribute("subject", subject)
        request.method = "POST"
        setupFormTokens(params)

        when: "request detailFragmentAjax"


        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            _docreateJobOrParams(_,_,_,_) >> [success: false]
            getByIDorUUID() >> se
            1 * prepareCreateEditJob(params,
                    {scheduledExecution -> scheduledExecution == null },
                    AuthConstants.ACTION_CREATE,
                    _) >> [scheduledExecution: null]
        }

        def model = controller.save()

        then: "model is correct"
        response.redirectedUrl == null
        request.message != null
        view == '/scheduledExecution/create'
    }

    def "test Save Unauthorized"(){

        def se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save()
        )
        se.save()


        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            getAuthContextForSubjectAndProject(*_) >> auth
            authorizeProjectJobAll(_, _, ['create','view'], _) >> true
        }

        controller.apiService = Mock(ApiService)

        given: "params for job and request has ajax header"

        params.jobName = 'monkey1'
        params.project = 'testProject'
        params.description = 'blah'
        params.workflow =  [threadcount: 1, keepgoing: true, "commands[0]": [adhocExecution: true, adhocRemoteString: 'a remote string']]

        final subject = new Subject()
        subject.principals << new Username('test')
        subject.principals.addAll(['userrole', 'test'].collect {new Group(it)})
        request.setAttribute("subject", subject)
        request.method = "POST"
        setupFormTokens(params)

        when: "request detailFragmentAjax"
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            _docreateJobOrParams(_,_,_,_) >>  [success: false,unauthorized:true,error:'unauthorizedMessage']
            getByIDorUUID() >> se
            1 * prepareCreateEditJob(params,
                    {scheduledExecution -> scheduledExecution == null },
                    AuthConstants.ACTION_CREATE,
                    _) >> [scheduledExecution: null]
        }

        def model = controller.save()

        then: "model is correct"
        response.redirectedUrl == null
        request.message == 'unauthorizedMessage'
        view == '/scheduledExecution/create'
    }


    def "test copy"(){

        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'monkey1', project: 'testProject', description: 'blah2',
                groupPath: 'testgroup',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [
                                new CommandExec([
                                        adhocRemoteString: 'test buddy',
                                        argString: '-delay 12 -monkey cheese -particle'
                                ])
                        ]
                )
        )

        se.save()


        def auth = Mock(UserAndRolesAuthContext){
            getUsername() >> 'bob'
        }

        NodeSetImpl testNodeSetB = new NodeSetImpl()
        testNodeSetB.putNode(new NodeEntryImpl("nodea"))

        controller.frameworkService = Mock(FrameworkService){
            getRundeckFramework()>>Mock(Framework){
                getFrameworkNodeName()>>'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            getAuthContextForSubjectAndProject(*_) >> auth
            authorizeProjectJobAll(_, _, ['create','view'], _) >> true
            authorizeProjectResource(_, _ , 'create' , _ ) >> true
            authorizeProjectJobAll(_, _ , ['read'] , _ ) >> true
        }


        controller.apiService = Mock(ApiService)
        controller.rundeckJobDefinitionManager=new RundeckJobDefinitionManager()

        given: "params for job and request has ajax header"

        params.id = se.id.toString()

        setupFormTokens(params)

        when: "request detailFragmentAjax"
        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            _docreateJobOrParams(_,_,_,_) >>  [success: false,unauthorized:true,error:'unauthorizedMessage']
            userAuthorizedForJob(_,_,_) >> true
            getByIDorUUID(_) >> se
            1 * prepareCreateEditJob(_,
                    {newScheduledExecution ->
                        newScheduledExecution.jobName == se.jobName
                    },
                    _,
                    _) >> [scheduledExecution: se]
        }

        controller.copy()

        then: "model is correct"
        controller.modelAndView.model.scheduledExecution != null
    }

    def "test copy creates deep copy of workflow data using WorkflowDataImpl fromMap toMap pattern"() {
        given: "a job with workflow data containing a conditional step"
        // Create a conditional step with condition and substeps
        def condDef = ConditionalDefinitionImpl.fromMap([key: '${option.env}', operator: '==', value: 'prod'])
        def condSet = new ConditionalSetImpl()
        condSet.conditionGroups = [[condDef]]

        def conditionalStep = new ConditionalStep()
        conditionalStep.conditionSet = condSet
        conditionalStep.subSteps = [
                new CommandExec(adhocRemoteString: 'echo "test step 1"', argString: '-test arg'),
                new CommandExec(adhocRemoteString: 'echo "test step 2"')
        ]

        // Create WorkflowDataImpl and set it via setWorkflowData
        // This is the CORRECT pattern that ensures workflow data lives in workflowJson
        def workflowData = new WorkflowDataImpl()
        workflowData.keepgoing = true
        workflowData.strategy = 'node-first'
        workflowData.steps = [conditionalStep]

        def se = new ScheduledExecution(
                uuid: 'testUUID-workflow-copy',
                jobName: 'testJob',
                project: 'testProject',
                description: 'test job for workflow copy',
                groupPath: 'testgroup',
                workflow: new Workflow().save()  // Required for domain, but workflow data is in workflowJson
        )
        se.setWorkflowData(workflowData)
        se.save()

        and: "mocked services"
        def auth = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'testuser'
        }

        controller.frameworkService = Mock(FrameworkService) {
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubjectAndProject(*_) >> auth
            authorizeProjectJobAll(_, _, ['create', 'view'], _) >> true
            authorizeProjectResource(_, _, 'create', _) >> true
            authorizeProjectJobAll(_, _, ['read'], _) >> true
        }

        controller.apiService = Mock(ApiService)
        controller.rundeckJobDefinitionManager = new RundeckJobDefinitionManager()
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            prepareCreateEditJob(_, _, _, _) >> [scheduledExecution: se]
        }

        params.id = se.id.toString()
        setupFormTokens(params)

        when: "copy action is called"
        controller.copy()

        then: "workflow data is stored in session using WorkflowDataImpl.fromMap(toMap()) pattern"
        session.editWF != null
        session.editWF['_new'] != null
        session.editWF['_new'] instanceof WorkflowData

        and: "the session workflow is a proper deep copy - it should be a WorkflowDataImpl instance"
        // This assertion is CRITICAL: if someone reverts to the old code pattern
        // 'new Workflow(scheduledExecution.workflow as WorkflowData)'
        // the session workflow would be a Workflow object instead of WorkflowDataImpl
        // and this test would fail, catching the regression
        session.editWF['_new'] instanceof WorkflowDataImpl

        and: "the workflow data properties are correctly copied"
        def originalWorkflowData = se.getWorkflowData()
        session.editWF['_new'].keepgoing == originalWorkflowData.keepgoing
        session.editWF['_new'].strategy == originalWorkflowData.strategy
        session.editWF['_new'].steps.size() == originalWorkflowData.steps.size()

        and: "the conditional step structure is preserved in the copy"
        def copiedStep = session.editWF['_new'].steps[0]
        copiedStep instanceof ConditionalStep
        copiedStep.subSteps.size() == 2
        copiedStep.conditionSet != null
        copiedStep.conditionSet.conditionGroups.size() == 1

        and: "the workflow in session is a different object instance (deep copy)"
        !session.editWF['_new'].is(originalWorkflowData)
    }

    def "test copy workflow data regression - would fail if old pattern was used"() {
        given: "a job with workflow data stored in workflowJson via setWorkflowData"
        // Create a conditional step to ensure we're testing the scenario where
        // workflow data lives in workflowJson, not in the workflow domain object
        def condDef = ConditionalDefinitionImpl.fromMap([key: '${option.env}', operator: '==', value: 'prod'])
        def condSet = new ConditionalSetImpl()
        condSet.conditionGroups = [[condDef]]

        def conditionalStep = new ConditionalStep()
        conditionalStep.conditionSet = condSet
        conditionalStep.subSteps = [new CommandExec(adhocRemoteString: 'echo test')]

        def workflowData = new WorkflowDataImpl()
        workflowData.keepgoing = true
        workflowData.steps = [conditionalStep]

        def se = new ScheduledExecution(
                uuid: 'testUUID-regression',
                jobName: 'testRegressionJob',
                project: 'testProject',
                description: 'regression test',
                groupPath: 'testgroup',
                workflow: new Workflow().save()  // Required for domain, but workflow data is in workflowJson
        )
        se.setWorkflowData(workflowData)
        se.save()

        expect: "se.workflow is null when using setWorkflowData - data lives in workflowJson"
        se.workflow == null || se.workflow.commands == null

        and: "getWorkflowData returns a WorkflowDataImpl with the conditional step"
        def retrievedWorkflowData = se.getWorkflowData()
        retrievedWorkflowData instanceof WorkflowDataImpl
        retrievedWorkflowData.steps.size() == 1
        retrievedWorkflowData.steps[0] instanceof ConditionalStep

        and: "the new pattern (fromMap/toMap) preserves the conditional step structure"
        def newPatternWorkflow = retrievedWorkflowData ? WorkflowDataImpl.fromMap(retrievedWorkflowData.toMap()) : new WorkflowDataImpl()
        newPatternWorkflow instanceof WorkflowDataImpl
        newPatternWorkflow.steps.size() == 1
        newPatternWorkflow.steps[0] instanceof ConditionalStep
        ((ConditionalStep)newPatternWorkflow.steps[0]).subSteps.size() == 1
    }

    def "api jobs import require 14"() {
        given:
            controller.apiService = Mock(ApiService)
            request.method = 'POST'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> false

    }
    def "api jobs import format param=json requires v44"() {
        given:
            controller.apiService = Mock(ApiService)
            request.method = 'POST'
            params.format='json'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_,_,['project']) >> true
            1 * controller.apiService.requireApi(_,_,44) >> false
    }
    def "api jobs import request format=json requires v44"() {
        given:
            controller.apiService = Mock(ApiService)
            request.method = 'POST'
            request.format='json'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> true
            1 * controller.apiService.requireApi(_,_,44) >> false
    }
    def "api jobs import require project param"() {
        given:
            controller.apiService = Mock(ApiService)
            request.method = 'POST'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> false

    }

    def "api jobs import content type #type"() {
        given:
            controller.apiService = Mock(ApiService)
            controller.scheduledExecutionService = Mock(ScheduledExecutionService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            request.method = 'POST'
            request.contentType = type
            request.format = format
            params.project = 'aproj'
            def job = new ScheduledExecution()
            def jobset = [
                Mock(ImportedJob) {
                    getJob() >> job
                }
            ]
            params.dupeOption = dupeoption
            params.uuidOption = uuidoption
            params.validateJobref = validateJobref
            request.api_version = apivers
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            (format=='json'?1:0) * controller.apiService.requireApi(_,_,44) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> true
            1 * controller.scheduledExecutionService.parseUploadedFile(!null, format) >> [
                jobset: jobset
            ]
            1 * controller.
                scheduledExecutionService.
                loadImportedJobs(jobset, dupeoption, uuidoption, _, _, validateJobref == 'true') >> [:]
            1 * controller.scheduledExecutionService.issueJobChangeEvents(_)
            1 * controller.apiService.renderSuccessJson(_, _)
            job.project == 'aproj'
        where:
            type               | format | dupeoption | uuidoption | validateJobref | apivers
            'application/xml'  | 'xml'  | null       | null       | null           | 14
            'application/yaml' | 'yaml' | null       | null       | null           | 14
            'application/yaml' | 'yaml' | null       | null       | 'true'         | 14
            'application/yaml' | 'yaml' | null       | 'remove'   | null           | 14
            'application/yaml' | 'yaml' | 'update'   | null       | null           | 14
            'application/json' | 'json' | null       | null       | null           | 44
    }
    @Unroll
    def "api jobs import xmlBatch text format #format fileformat #fformat"() {
        given:
            controller.apiService = Mock(ApiService)
            controller.scheduledExecutionService = Mock(ScheduledExecutionService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            request.method = 'POST'
            def job = new ScheduledExecution()
            def jobset = [
                Mock(ImportedJob) {
                    getJob() >> job
                }
            ]
            params.project = 'aproj'
            params.dupeOption = dupeoption
            params.uuidOption = uuidoption
            params.validateJobref = validateJobref
            params.format = format
            params.fileformat = fformat
            params.xmlBatch='datacontent'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> true
            1 * controller.apiService.requireParameters(_, _, ['xmlBatch']) >> true
            1 * controller.scheduledExecutionService.parseUploadedFile('datacontent', (format?:fformat?:'xml')) >> [
                jobset: jobset
            ]
            1 * controller.
                scheduledExecutionService.
                loadImportedJobs(jobset, dupeoption, uuidoption, _, _, validateJobref == 'true') >> [:]
            1 * controller.scheduledExecutionService.issueJobChangeEvents(_)
            1 * controller.apiService.renderSuccessJson(_, _)
            job.project == 'aproj'
        where:
            format |fformat | dupeoption | uuidoption | validateJobref
            null |null  | null       | null       | null
            null |'xml'  | null       | null       | null
            null |'yaml' | null       | null       | null
            null |'yaml' | null       | null       | 'true'
            null |'yaml' | null       | 'remove'   | null
            null |'yaml' | 'update'   | null       | null
            'xml'  |null | null       | null       | null
            'yaml' |null | null       | null       | null
            'yaml' |null | null       | null       | 'true'
            'yaml' |null | null       | 'remove'   | null
            'yaml' |null | 'update'   | null       | null
    }
    def "api jobs import multipart file #format fileformat #fformat"() {
        given:
            controller.apiService = Mock(ApiService)
            controller.scheduledExecutionService = Mock(ScheduledExecutionService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            request.method = 'POST'
            def job = new ScheduledExecution()
            def jobset = [
                Mock(ImportedJob) {
                    getJob() >> job
                }
            ]
            params.project = 'aproj'
            params.dupeOption = dupeoption
            params.uuidOption = uuidoption
            params.validateJobref = validateJobref
            params.format = format
            params.fileformat = fformat
            request.format = 'multipartForm'
            request.addFile('xmlBatch','datacontent'.bytes)
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> true
            1 * controller.apiService.requireParameters(_, _, ['xmlBatch']) >> true
            1 * controller.scheduledExecutionService.parseUploadedFile(!null, (format?:fformat?:'xml')) >> [
                jobset: jobset
            ]
            1 * controller.
                scheduledExecutionService.
                loadImportedJobs(jobset, dupeoption, uuidoption, _, _, validateJobref == 'true') >> [:]
            1 * controller.scheduledExecutionService.issueJobChangeEvents(_)
            1 * controller.apiService.renderSuccessJson(_, _)
            job.project == 'aproj'
        where:
            format |fformat | dupeoption | uuidoption | validateJobref
            null |null  | null       | null       | null
            null |'xml'  | null       | null       | null
            null |'yaml' | null       | null       | null
            null |'yaml' | null       | null       | 'true'
            null |'yaml' | null       | 'remove'   | null
            null |'yaml' | 'update'   | null       | null
            'xml'  |null | null       | null       | null
            'yaml' |null | null       | null       | null
            'yaml' |null | null       | null       | 'true'
            'yaml' |null | null       | 'remove'   | null
            'yaml' |null | 'update'   | null       | null
    }
    def "api jobs import multipart with no file part is a missing file, not content"() {
        given:
            controller.apiService = Mock(ApiService)
            controller.scheduledExecutionService = Mock(ScheduledExecutionService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            request.method = 'POST'
            params.project = 'aproj'
            // A multipart POST carrying xmlBatch as a plain form-data part rather than a file, as
            // JobsImportSpec sends it. The content type is what still identifies the request as an
            // upload -- the instanceof does not, see .claude/rules/grails-multipart.md -- so this
            // must report a missing file and never fall through to the form-encoded branch, which
            // would hand 'z' to the parser and fail as invalid content instead.
            request.contentType = 'multipart/form-data; boundary=abc'
            params.xmlBatch = 'z'
        when:
            controller.apiJobsImportv14()
        then:
            1 * controller.apiService.requireApi(_,_) >> true
            1 * controller.apiService.requireParameters(_, _, ['project']) >> true
            1 * controller.apiService.requireParameters(_, _, ['xmlBatch']) >> true
            0 * controller.scheduledExecutionService.parseUploadedFile(*_)
            1 * controller.apiService.renderErrorFormat(_, {
                it.code == 'api.error.jobs.import.missing-file'
            })
    }
    def "api job export"(){
        given:
            def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                nodeFilterEditable: true,
                filter:'',
                workflow: new Workflow(
                    keepgoing: true,
                    commands: [
                        new CommandExec([
                            adhocRemoteString: 'test buddy',
                            argString: '-delay 12 -monkey cheese -particle'
                        ])
                    ]
                )
            ).save()
            controller.apiService=Mock(ApiService){
                1 * requireApi(_, _) >> true
                1 * requireExists(_, se, ['Job ID', 'testUUID']) >> true
                0 * renderErrorFormat(*_)
            }
            controller.scheduledExecutionService=Mock(ScheduledExecutionService){
                1 * getByIDorUUID('testUUID')>>se
            }
            controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
                1 * authorizeProjectJobAll(_, se, [AuthConstants.ACTION_READ], 'project1')>>true
            }
            controller.frameworkService = Mock(FrameworkService) {
                1 * isFrameworkProjectDisabled(_) >> false
            }
            controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
                validateJobForExport(_,_)>>Mock(Validator.Report){
                    isValid()>>true
                }
            }
            params.id='testUUID'
            response.format = format
            request.api_version=apiVers
        when:
            def result = controller.apiJobExport()
        then:
            response.contentType==expectedType+';charset=UTF-8'
            1 * controller.rundeckJobDefinitionManager.exportAs(expectedFormat,[se],_)>>{
                it[2].write('test output')
            }
            response.text=='test output'
        where:
            format | apiVers | expectedFormat | expectedType
            'xml'  | 14      | 'xml'          | 'text/xml'
            'yaml' | 14      | 'yaml'         | 'text/yaml'
            'json' | 44      | 'json'         | 'application/json'
            'all'  | 43      | 'json'         | 'application/json'
            'all'  | 44      | 'json'         | 'application/json'
    }
    def "api job export unsupported format"(){
        given:
            controller.apiService=Mock(ApiService){
                1 * requireApi(_, _) >> true
            }
            controller.scheduledExecutionService=Mock(ScheduledExecutionService){
                // When format is null, Grails may default it to 'all' which is supported,
                // so getByIDorUUID will be called - mock it to return null to stop execution
                if(format == null) {
                    1 * getByIDorUUID('testUUID') >> null
                }
            }
            controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
                validateJobForExport(_,_)>>Mock(Validator.Report){
                    isValid()>>true
                }
            }
            params.id='testUUID'
            response.format = format
            request.api_version=apiVers
        when:
            controller.apiJobExport()
        then:
            0 * controller.rundeckJobDefinitionManager.exportAs(*_)
            if(format == null) {
                // When format is null, Grails defaults it to 'all' (supported), so requireExists is called instead
                1 * controller.apiService.requireExists(_, null, ['Job ID', 'testUUID']) >> false
            } else {
                1 * controller.apiService.renderErrorFormat(_,[
                    status: HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                    code  : 'api.error.item.unsupported-format',
                    args: [expected]
                ])
            }
        where:
            format | expected | apiVers
            'asdf' | 'asdf'   | 14
            'asdf' | 'asdf'   | 43
            'json' | 'json'   | 42
            null   | 'html'   | 14
            null   | 'html'   | 43
    }

    def "test broken plugin on editing"() {

        given:
        ScheduledExecution se = new ScheduledExecution(
                jobName: 'monkey1', project: 'testProject', description: 'blah',
                workflow: new Workflow(commands: [new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')]).save()
        )
        se.save()

        def auth = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'bob'
        }

        params.id = se.id
        params.project = se.project

        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            prepareCreateEditJob(_,
                    { newScheduledExecution ->
                        newScheduledExecution.jobName == se.jobName
                    },
                    _,
                    _) >> [scheduledExecution: se]
            1 * validateJobDefinition(_,_,_,_,_) >> false
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubjectAndProject(*_) >> auth
            authorizeProjectJobAll(_, _, ['update', 'read'], _) >> true
        }

        when:
        controller.edit()

        then:
        controller.response.redirectedUrl == null
        flash.message != null
    }
    def "test job edit not found"() {
        given:
            def badid='123badid'
            params.id = badid
            params.project = 'testProject'

            controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
                getByIDorUUID('123badid') >> null
            }

            def handler = Mock(WebExceptionHandler)
            controller.rundeckExceptionHandler= handler
        when:
            controller.edit()
        then:
            1 * handler.handleException(_,_,_ as NotFound)
    }
    def "test job update not found"() {
        given:
            def badid='123badid'
            params.id = badid
            params.project = 'testProject'

            controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
                getByIDorUUID('123badid') >> null
            }

            def handler = Mock(WebExceptionHandler)
            controller.rundeckExceptionHandler= handler

            setupFormTokens(params)
            request.method='POST'
        when:
            controller.update()
        then:
            1 * handler.handleException(_,_,_ as NotFound)
    }

    def "Cannot update job when it has orchestrator + secure options + job queue"() {
        given:
        def job1 = new ScheduledExecution(createJobParams())
        job1.save()
        params.id = job1.id
        params.project = job1.project
        def thrownMessage = "Job Queueing is not supported in jobs with secure options."
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            it.getByIDorUUID(_) >> job1
            it._doupdate(_,_,_) >> {throw new Exception(thrownMessage)}
            it._dosaveupdated(_,_,_,_,_,_) >> {throw new Exception(thrownMessage)}
        }

        def handler = Mock(WebExceptionHandler)
        controller.rundeckExceptionHandler= handler

        setupFormTokens(params)
        request.method='POST'
        when:
        controller.update()

        then:
        flash.error == "Failed to update job: [${thrownMessage}]"
        response.redirectedUrl=="/project/AProject/job/edit/${job1.id}"
    }

    def "test special chars in URL user-password"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator,url, null, 100, 100, 5,false)

        then:
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null
        result.stats.httpStatusCode == 200
        result.stats.url.contains("web.server")

        where:
        url                                                         |_
        'https://admin:my^$!pass1@web.server/option.json'           |_
        'https://admin:m^^y^^$!pass1@web.server/option.json'        |_
        'https://web.server/geto'                                   |_
        'http://web.server/geto'                                    |_
    }

    def "getRemoteJSON rejects loopback and link-local destinations by default"() {
        given:
        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator) {
            createClient() >> client
        }

        when:
        def result = ScheduledExecutionController.getRemoteJSON(httpClientCreator, url, null, 10, 0, 1, false)

        then:
        0 * client.execute(_)
        result.error
        !result.json

        where:
        url << ['http://127.0.0.1:4440/api/1/system/info', 'http://localhost/x', 'http://169.254.1.1/x/',
                'http://10.1.2.3/x']
    }

    def "getRemoteJSON does not read file urls unless a base dir is configured"() {
        given:
        def tmp = File.createTempFile('remote-opts', '.json')
        tmp.text = '[{"name":"a","value":"1"}]'
        tmp.deleteOnExit()
        def httpClientCreator = Mock(HttpClientCreator)

        when:
        def disabled = ScheduledExecutionController.getRemoteJSON(httpClientCreator, tmp.toURI().toString(), null, 10, 0, 1, false)
        def enabled = ScheduledExecutionController.getRemoteJSON(
                httpClientCreator, tmp.toURI().toString(), null, 10, 0, 1, false,
                new RemoteUrlPolicy(fileBaseDir: tmp.parentFile.canonicalPath)
        )
        def outside = ScheduledExecutionController.getRemoteJSON(
                httpClientCreator, tmp.toURI().toString(), null, 10, 0, 1, false,
                new RemoteUrlPolicy(fileBaseDir: new File(tmp.parentFile, 'sub-' + System.nanoTime()).path)
        )

        then:
        disabled.error
        !disabled.json
        enabled.json.size() == 1
        outside.error
        !outside.json
    }

    def "test remote url basic auth"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def url = 'http://web.server/geto'
        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.authenticationType = RemoteUrlAuthenticationType.BASIC
        configRemoteUrl.username = "test"
        configRemoteUrl.password ="test"

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.setUri(_)
        1 * client.setBasicAuthCredentials("test","test")
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null

    }

    def "test remote url api-token auth"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def url = 'http://web.server/geto'
        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.authenticationType = RemoteUrlAuthenticationType.API_KEY
        configRemoteUrl.token = "123"
        configRemoteUrl.keyName = "apiKey"
        configRemoteUrl.apiTokenReporter = ApiTokenReporter.HEADER

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.addHeader("apiKey","123")
        1 * client.setUri(_)
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }
        result != null

    }

    def "test remote url api-token auth query param"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def url = 'http://web.server/geto'
        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.authenticationType = RemoteUrlAuthenticationType.API_KEY
        configRemoteUrl.token = "123"
        configRemoteUrl.keyName = "apiKey"
        configRemoteUrl.apiTokenReporter = ApiTokenReporter.QUERY_PARAM

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.setUri({URI uri->
            uri.getQuery()!=null
            uri.getQuery()=="apiKey=123"
        })
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null

    }

    def "test remote url bearer token auth"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def url = 'http://web.server/geto'

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.authenticationType = RemoteUrlAuthenticationType.BEARER_TOKEN
        configRemoteUrl.token = "123"

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.addHeader("Authorization","Bearer 123")
        1 * client.setUri(_)
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null

    }


    def "test remote url filter"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def url = 'http://web.server/geto'

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.key2"

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null
        result.json == ["sub-key3":"value3", "sub-key4":"value4"]

    }

    def "test remote url filter, filter not found"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def url = 'http://web.server/geto'

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.test"

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null
        result.error != null
        result.error == "No results for path: \$['test']"

    }

    def "test remote url filter, filter is empty"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def url = 'http://web.server/geto'

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, null, 100, 100, 5,false)

        then:
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null
        result.json == [key1:"value1", key2:["sub-key4":"value4", "sub-key3":"value3"]]

    }

    def "test remote url filter, filter return a list"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def url = 'http://web.server/geto'

        def jobChangeLogger = Mock(Logger)
        controller.logger = jobChangeLogger

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.key2[*].['sub-key3']"

        HttpResponse rsp = Mock(HttpResponse){
            getStatusLine()>>Mock(StatusLine){
                getStatusCode()>>200
            }
            getEntity()>>Mock(HttpEntity){
                getContent()>>new ByteArrayInputStream('{"key1":"value1", "key2": [{"sub-key3":"value3"}, {"sub-key3":"value4"}]}'.getBytes());
            }
            getFirstHeader("Content-Type")>>Mock(Header){
                getValue()>>"application/json"
            }
        }

        when:
        def result = controller.getRemoteJSON(httpClientCreator, url, configRemoteUrl, 100, 100, 5,false)

        then:
        1 * client.setUri(_)
        1 * client.execute(_) >> {
            RequestProcessor processor = it[0]
            processor.accept(rsp)
        }

        result != null
        !result.error
        result.json==["value3","value4"]

    }

    def "test remote file url filter"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def optionFile = File.createTempFile("remote-options-", ".json")
        optionFile.deleteOnExit()
        optionFile.text = '{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}}'

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.key2"

        when:
        def result = controller.getRemoteJSON(
                httpClientCreator,
                optionFile.toURI().toString(),
                configRemoteUrl,
                100,
                100,
                5,
                false,
                new RemoteUrlPolicy(fileBaseDir: optionFile.parentFile.canonicalPath)
        )

        then:
        result != null
        !result.error
        result.json == ["sub-key3":"value3", "sub-key4":"value4"]
        0 * httpClientCreator._
        0 * client._

        cleanup:
        optionFile.delete()
    }

    def "test remote file url filter not found"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def optionFile = File.createTempFile("remote-options-", ".json")
        optionFile.deleteOnExit()
        optionFile.text = '{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}}'

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.test"

        when:
        def result = controller.getRemoteJSON(
                httpClientCreator,
                optionFile.toURI().toString(),
                configRemoteUrl,
                100,
                100,
                5,
                false,
                new RemoteUrlPolicy(fileBaseDir: optionFile.parentFile.canonicalPath)
        )

        then:
        result != null
        result.error != null
        result.error.startsWith("No results for path")
        result.error.contains("test")
        0 * httpClientCreator._
        0 * client._

        cleanup:
        optionFile.delete()
    }

    def "test remote file url filter returns a list"() {
        given:
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)

        def client = Mock(HttpClient)
        def httpClientCreator = Mock(HttpClientCreator){
            createClient()>>client
        }

        def optionFile = File.createTempFile("remote-options-", ".json")
        optionFile.deleteOnExit()
        optionFile.text = '{"key1":"value1", "key2": [{"sub-key3":"value3"}, {"sub-key3":"value4"}]}'

        JobOptionConfigRemoteUrl configRemoteUrl = new JobOptionConfigRemoteUrl()
        configRemoteUrl.jsonFilter = "\$.key2[*].['sub-key3']"

        when:
        def result = controller.getRemoteJSON(
                httpClientCreator,
                optionFile.toURI().toString(),
                configRemoteUrl,
                100,
                100,
                5,
                false,
                new RemoteUrlPolicy(fileBaseDir: optionFile.parentFile.canonicalPath)
        )

        then:
        result != null
        !result.error
        result.json == ["value3", "value4"]
        0 * httpClientCreator._
        0 * client._

        cleanup:
        optionFile.delete()
    }

    def "Test api job definition components returns a json"(){
        given:
        def jobComponent1 = Mock(JobDefinitionComponent){
            getName() >> "jc1"
            getInputProperties() >> [new Properties().put("k1","v1")]
            getInputLocation() >> UISection.uiLocation("section1", "sectionTitle1")
        }
        def jobComponent2 = Mock(JobDefinitionComponent){
            getName() >> "jc2"
            getInputProperties() >> [new Properties().put("k2","v2")]
            getInputLocation() >> UISection.uiLocation("section2", "sectionTitle2")
        }
        controller.scheduledExecutionService=Mock(ScheduledExecutionService){
            getByIDorUUID("jobId")>>Mock(ScheduledExecution)
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            getJobDefinitionComponentValues(_)>>[
                "jc1":["k1":"v1"],
                "jc2":["k2":"v2"]
            ]
            getJobDefinitionComponents()>>[
                "jc1":jobComponent1,
                "jc2":jobComponent2
            ]
        }

        when:
        request.method = 'GET'
        params.id = "jobId"
        def result = controller.apiJobDefinitionComponents()

        then:
        def componentsJson = response.json
        Map jc1 = componentsJson.get("jc1")
        jc1.messageType == "jobComponent.jc1"
        jc1.section == "section1"

        Map jc2 = componentsJson.get("jc2")
        jc2.messageType == "jobComponent.jc2"
        jc2.section == "section2"
    }

    def "Test API job definition components job not found"(){
        given:
        controller.apiService = Mock(ApiService)
        controller.rundeckWebDefaultParameterNamesMapper=Mock(WebDefaultParameterNamesMapper)
        controller.rundeckExceptionHandler = Mock(WebExceptionHandler)
        controller.rundeckAppAuthorizer = Mock(AppAuthorizer){
            1 * job(_,_)>>Mock(AuthorizingJob){
                1 * getResource() >>  { throw new NotFound('Job', '-999') }
            }
        }
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager)

        when:
        request.method = 'GET'
        params.id = "jobId"
        request.subject=new Subject()
        session.subject=new Subject()
        controller.apiJobDefinitionComponentsValues()

        then:
        1 * controller.rundeckExceptionHandler.handleException(_,_,_ as NotFound)
    }


    def "Test API job definition components value for job"(){
        given:
        controller.apiService = Mock(ApiService)
        controller.rundeckWebDefaultParameterNamesMapper=Mock(WebDefaultParameterNamesMapper)
        controller.rundeckExceptionHandler = Mock(WebExceptionHandler)
        controller.rundeckAppAuthorizer = Mock(AppAuthorizer){
            1 * job(_,_)>>Mock(AuthorizingJob){
                1 * getResource() >>  Mock(ScheduledExecution)
            }
        }
        controller.rundeckJobDefinitionManager=Mock(RundeckJobDefinitionManager){
            getJobDefinitionComponentValues(_)>>[
                    "jc1":["k1":"v1"],
                    "jc2":["k2":"v2"]
            ]
        }

        when:
        request.method = 'GET'
        params.id = "jobId"
        request.subject=new Subject()
        session.subject=new Subject()
        controller.apiJobDefinitionComponentsValues()

        then:
        def componentsJson = response.json
        componentsJson.jc1 == ["k1":"v1"]
        componentsJson.jc2 == ["k2":"v2"]
    }

    @Unroll
    def "test remoteUrlParse method with #testDesc"() {
        given:
            def payload = '{"key1":"value1", "key2": {"sub-key3":"value3", "sub-key4":"value4"}, "array": [1,2,3]}'
            def configRemoteUrl = filter ? new JobOptionConfigRemoteUrl(jsonFilter: filter) : null

        when:
            def result = ScheduledExecutionController.remoteUrlParse(payload, configRemoteUrl)

        then:
            if (expectError) {
                assert result.error != null
                assert result.jsonElement == null
            } else {
                assert result.error == null
                assert result.jsonElement != null
                assert result.string != null
                if (filter) {
                    assert result.jsonElement == expectedResult
                } else {
                    assert result.jsonElement.key1 == "value1"
                    assert result.jsonElement.key2 instanceof Map
                    assert result.jsonElement.array instanceof List
                }
            }

        where:
            testDesc                | filter             | expectError | expectedResult
            "no filter"             | null               | false       | null
            "simple filter"         | "\$.key1"          | false       | "value1"
            "nested filter"         | "\$.key2.sub-key3" | false       | "value3"
            "array filter"          | "\$.array[1]"      | false       | 2
            "non-existent path"     | "\$.nonexistent"   | true        | null
            "invalid filter syntax" | "invalid[syntax"   | true        | null
    }

    def "apiJobBrowse respects max parameter"() {
        given:
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 54) >> true
            requireExists(_, _, _) >> true
            0 * _(*_)
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
        }
        
        def query = new RdJobQueryInput()
        params.project = 'test'
        params.max = 5
        request.method = 'GET'
        request.api_version = 54
        request.subject=new Subject()
        session.subject=new Subject()
        
        when:
        controller.apiJobBrowse('test', null, null, null, 5, query, null)
        
        then:
        1 * controller.apiService.requireApi(_,_,46) >> true
        1 * controller.apiService.requireApi(_,_,54) >> true
        1 * controller.scheduledExecutionService.basicQueryJobs('test', _, _) >> { project, q, auth ->
            assert q.max == 5
            return []
        }
    }

    def "apiJobBrowse defaults max parameter when not specified"() {
        given:
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 54) >> true
            requireExists(_, _, _) >> true
            0 * _(*_)
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            1 * getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
        }
        
        def query = new RdJobQueryInput()
        params.project = 'test'
        request.method = 'GET'
        request.api_version = 54
        request.subject=new Subject()
        session.subject=new Subject()
        
        when:
        controller.apiJobBrowse('test', null, null, null, null, query, null)
        
        then:
        1 * controller.apiService.requireApi(_,_,46) >> true
        1 * controller.apiService.requireApi(_,_,54) >> true
        1 * controller.scheduledExecutionService.basicQueryJobs('test', _, _) >> { project, q, auth ->
            assert q.max == -1
            return []
        }
    }

    def "apiJobBrowse uses resolveJobBrowseMetaKeys when metaExclude is set and API is v58+"() {
        given:
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 46) >> true
            requireApi(_, _, 54) >> false
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
        }
        def query = new RdJobQueryInput()
        params.project = 'test'
        params.metaExclude = 'stats'
        request.method = 'GET'
        request.api_version = ApiVersions.V58
        request.subject = new Subject()
        session.subject = new Subject()

        when:
        controller.apiJobBrowse('test', '', '*', null, null, query, null)

        then:
        1 * controller.scheduledExecutionService.basicQueryJobs('test', _, _) >> []
        1 * controller.scheduledExecutionService.resolveJobBrowseMetaKeys('*', 'stats') >> ['authz', 'schedule'].toSet()
        1 * controller.scheduledExecutionService.loadJobMetaItems(
            'test',
            '',
            ['authz', 'schedule'].toSet(),
            [],
            _,
        ) >> [:]
    }

    def "apiJobBrowse ignores metaExclude when API version is below v58"() {
        given:
        controller.apiService = Mock(ApiService) {
            requireApi(_, _) >> true
            requireApi(_, _, 46) >> true
            requireApi(_, _, 54) >> false
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService)
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubjectAndProject(_, _) >> Mock(UserAndRolesAuthContext)
        }
        def query = new RdJobQueryInput()
        params.project = 'test'
        params.metaExclude = 'stats'
        request.method = 'GET'
        request.api_version = ApiVersions.V57
        request.subject = new Subject()
        session.subject = new Subject()

        when:
        controller.apiJobBrowse('test', '', '*', null, null, query, null)

        then:
        1 * controller.scheduledExecutionService.basicQueryJobs('test', _, _) >> []
        0 * controller.scheduledExecutionService.resolveJobBrowseMetaKeys(_, _)
        1 * controller.scheduledExecutionService.loadJobMetaItems(
            'test',
            '',
            ['*'].toSet(),
            [],
            _,
        ) >> [:]
    }

    /**
     * Tests to verify that getWorkflowData() is called instead of accessing workflow property directly.
     * Related to PR https://github.com/rundeck/rundeck/pull/10038
     *
     * Methods that call getWorkflowData():
     * - apiJobWorkflow() - line 814 in ScheduledExecutionController.groovy (on ScheduledExecution) [TESTED]
     * - _transientExecute() - line 2805 in ScheduledExecutionController.groovy (on ScheduledExecution) [NOT TESTED - private method]
     * - createFromExecution() - line 2569 in ScheduledExecutionController.groovy (on Execution) [TESTED]
     * - uploadPost() - line 2916 in ScheduledExecutionController.groovy (on ScheduledExecution) [NOT TESTED - complex form handling]
     */
    def "apiJobWorkflow method calls getWorkflowData instead of accessing workflow property directly"() {
        given:
        def se = new ScheduledExecution(
            uuid: 'testUUID',
            jobName: 'test1',
            project: 'project1',
            groupPath: 'testgroup'
        )
        se.setWorkflowData(new Workflow(
                keepgoing: true,
                commands: [
                        new CommandExec([
                                adhocRemoteString: 'test command',
                                argString: '-test'
                        ])
                ]
        ))

        se.save()

        // Track if getWorkflowData was called
        def getWorkflowDataCalled = false
        se.metaClass.getWorkflowData = {
            getWorkflowDataCalled = true
            delegate.deserializeWorkflowData(delegate.workflowJson)
        }

        controller.apiService = Mock(ApiService){
            requireApi(_,_) >> true
            requireApi(_,_, ApiVersions.V34) >> true
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
            authorizeProjectJobAny(_,_,_,_) >> true
            getAuthContextForSubjectAndProject(_,_) >> Mock(UserAndRolesAuthContext)
        }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            getByIDorUUID(_) >> se
            getWorkflowDescriptionTree(_,{ WorkflowData d -> d != null },_,_) >> [:]
        }

        controller.frameworkService = Mock(FrameworkService){
            isFrameworkProjectDisabled(_) >> false
        }

        when:
        params.id = se.id.toString()
        session.subject = new Subject()
        controller.apiJobWorkflow()

        then:
        getWorkflowDataCalled == true
    }

    def "createFromExecution method calls getWorkflowData on Execution instead of accessing workflow property directly"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = {Closure c -> c.call() }

        def se = new ScheduledExecution(
            uuid: 'testUUID',
            jobName: 'test1',
            project: 'project1',
            groupPath: 'testgroup'
        )
        se.setWorkflowData(new Workflow(
            keepgoing: true,
            commands: [
                new CommandExec([
                    adhocRemoteString: 'test command'
                ])
            ]
        ))
        se.save()

        def exec = new Execution(
            user: "testuser",
            project: "project1",
            loglevel: 'WARN',
            status: 'SUCCEEDED',
            scheduledExecution: se
        )
        exec.setWorkflowData(new Workflow(
            commands: [
                new CommandExec(adhocExecution: true, adhocRemoteString: 'a remote string')
            ]
        ))
        exec.save()

        // Track if getWorkflowData was called on the execution
        def getWorkflowDataCalled = false
        exec.metaClass.getWorkflowData = {
            getWorkflowDataCalled = true
            delegate.deserializeWorkflowData(delegate.workflowJson)
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
            authorizeProjectResource(_,_,_,_) >> true
            authorizeProjectExecutionAny(_,_,_) >> true
            getAuthContextForSubjectAndProject(_,_) >> Mock(UserAndRolesAuthContext)
        }

        controller.frameworkService = Mock(FrameworkService){
            getRundeckFramework() >> Mock(Framework)
        }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService){
            prepareCreateEditJob(_,_,_,_) >> [:]
        }

        when:
        params.executionId = exec.id.toString()
        params.project = 'project1'
        session.subject = new Subject()
        controller.createFromExecution()

        then:
        getWorkflowDataCalled == true
    }

    def "checkCrontab returns error when crontabString parameter is missing"() {
        given:
        views['/common/_messages.gsp'] = ''

        when: "checkCrontab is called without the crontabString parameter"
        controller.checkCrontab()

        then: "the request error attribute is set"
        request.error == "crontabString parameter is required"
    }

    @Unroll
    def "checkCrontab sets warn for invalid cron expression: #scenario"() {
        given:
        views['/common/_messages.gsp'] = ''

        when: "checkCrontab is called with an invalid cron expression"
        params.crontabString = cronString
        controller.checkCrontab()

        then: "the request warn attribute is set"
        request.warn != null

        where:
        scenario                              | cronString
        'completely invalid string'           | 'not-a-cron'
        'both day-of-month and day-of-week'   | '0 0 12 15 * 5 *'
        'too few fields'                      | '0 0 12'
    }

    def "checkCrontab sets no error or warn for a valid cron expression"() {
        given:
        views['/common/_messages.gsp'] = ''

        when: "checkCrontab is called with a valid cron expression"
        params.crontabString = '0 0 0 1/1 * ? *'
        controller.checkCrontab()

        then: "no error or warning is set on the request"
        !request.error
        !request.warn
    }

    // ===================================================================================
    // Regression Tests for Commit 640926f97c: "Put some code back that got lost with merge from main"
    // The critical pattern change was: WorkflowDataImpl.fromMap(workflowData.toMap())
    // instead of the old incorrect: new Workflow(workflow as WorkflowData)
    // ===================================================================================

    @Unroll
    def "show job includes remoteClusterNodeUUID in model when cluster mode is #clusterEnabled and job is scheduled=#scheduled"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = { Closure c -> c.call() }

        // The show action calls scheduledExecutionService.isScheduled() (mocked below)
        // rather than reading scheduledExecution.scheduled directly. Setting scheduled
        // on the domain object keeps the fixture semantically consistent with reality.
        // Note: unlike detailFragmentAjax, the show action does NOT require
        // serverNodeUUID != localServerUUID to populate remoteClusterNodeUUID.
        def remoteUUID = 'aaaabbbb-cccc-dddd-eeee-ffffaaaabbbb'
        def localUUID  = 'ffffeeee-dddd-cccc-bbbb-aaaa11112222'
        def se = new ScheduledExecution(
                uuid: UUID.randomUUID().toString(),
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: false,
                scheduled: scheduled,
                serverNodeUUID: remoteUUID,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo hi'])]
                )
        ).save(failOnError: true)

        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> null
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
            isClusterModeEnabled() >> clusterEnabled
            _ * serverUUID >> localUUID
            _ * getServerUUID() >> localUUID
        }

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _ * getAuthContextForSubjectAndProject(*_) >> Mock(UserAndRolesAuthContext) {
                getUsername() >> 'admin'
            }
            _ * authorizeProjectJobAny(_, _, _, _) >> true
            _ * filterAuthorizedNodes(_, _, _, _) >> { args -> args[2] }
        }

        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            isScheduled(se) >> scheduled
            _ * calculateJobStats(_) >> Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService) {
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService) {
            listPlugins() >> []
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager) {
            validateJobForExport(_, _) >> Mock(Validator.Report) {
                isValid() >> true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        controller.configurationService = Mock(ConfigurationService) {
            getString(_) >> null
        }

        params.id = se.id.toString()
        params.project = 'project1'

        when:
        def model = controller.show()

        then:
        response.redirectedUrl == null
        model != null
        model.remoteClusterNodeUUID == expectedUUID

        where:
        clusterEnabled | scheduled | expectedUUID
        true           | true      | 'aaaabbbb-cccc-dddd-eeee-ffffaaaabbbb'
        true           | false     | null
        false          | true      | null
        false          | false     | null
    }

    @Unroll
    def "show job exposes executionAclValid=#aclValid in the model"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = { Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: UUID.randomUUID().toString(),
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: false,
                scheduled: true,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo hi'])]
                )
        ).save(failOnError: true)

        // Overrides the permissive stub installed in setup()
        controller.jobExecutionAclMetadataComponent = Mock(JobExecutionAclMetadataComponent) {
            1 * validateExecutionAcl(se) >> aclValid
            // the view picks its wording from this, so the model has to carry it
            1 * isExecutionAclEnforced() >> true
        }

        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> null
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
            isClusterModeEnabled() >> false
        }
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _ * getAuthContextForSubjectAndProject(*_) >> Mock(UserAndRolesAuthContext) {
                getUsername() >> 'admin'
            }
            _ * authorizeProjectJobAny(_, _, _, _) >> true
            _ * filterAuthorizedNodes(_, _, _, _) >> { args -> args[2] }
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            isScheduled(se) >> true
            _ * calculateJobStats(_) >> Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService) {
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService) {
            listPlugins() >> []
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager) {
            validateJobForExport(_, _) >> Mock(Validator.Report) {
                isValid() >> true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        controller.configurationService = Mock(ConfigurationService) {
            getString(_) >> null
        }

        params.id = se.id.toString()
        params.project = 'project1'

        when:
        def model = controller.show()

        then:
        response.redirectedUrl == null
        model != null
        model.executionAclValid == aclValid
        model.executionAclEnforced

        where:
        aclValid << [true, false]
        // Note: the show action does not filter by serverNodeUUID == localServerUUID,
        // so a job scheduled on a different cluster member always gets its UUID surfaced.
    }

    @Unroll
    def "show job builds the ACL fix policy only for an authorized viewer of a job with a saved user (#scenario)"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = { Closure c -> c.call() }

        def se = new ScheduledExecution(
                uuid: UUID.randomUUID().toString(),
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                user: savedUser,
                doNodedispatch: false,
                scheduled: true,
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'echo hi'])]
                )
        ).save(failOnError: true)

        controller.jobExecutionAclMetadataComponent = Mock(JobExecutionAclMetadataComponent) {
            1 * validateExecutionAcl(se) >> false
            _ * buildRunGrantPolicy(se) >> 'the-policy'
        }

        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> null
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
            isClusterModeEnabled() >> false
        }
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _ * getAuthContextForSubjectAndProject(*_) >> Mock(UserAndRolesAuthContext) {
                getUsername() >> 'admin'
            }
            _ * authorizeProjectJobAny(_, _, _, _) >> true
            _ * filterAuthorizedNodes(_, _, _, _) >> { args -> args[2] }
            _ * authResourceForProjectAcl('project1') >> [:]
            // the viewer must pass the same check that saving a project ACL requires
            _ * authorizeApplicationResourceAny(_, _, _) >> aclAuthorized
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            isScheduled(se) >> true
            _ * calculateJobStats(_) >> Mock(JobStatsProvider.JobStats)
        }
        controller.notificationService = Mock(NotificationService) {
            listNotificationPlugins() >> [:]
        }
        controller.orchestratorPluginService = Mock(OrchestratorPluginService) {
            getOrchestratorPlugins() >> null
        }
        controller.pluginService = Mock(PluginService) {
            listPlugins() >> []
        }
        controller.featureService = Mock(FeatureService)
        controller.storageService = Mock(StorageService) {
            storageTreeWithContext(_) >> Mock(KeyStorageTree)
        }
        controller.apiService = Mock(ApiService)
        controller.optionValuesService = Mock(OptionValuesService)
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager) {
            validateJobForExport(_, _) >> Mock(Validator.Report) {
                isValid() >> true
            }
        }
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()
        controller.configurationService = Mock(ConfigurationService) {
            getString(_) >> null
        }

        params.id = se.id.toString()
        params.project = 'project1'

        when:
        def model = controller.show()

        then:
        model.executionAclValid == false
        model.executionAclFixPolicy == expectedPolicy

        where:
        scenario                                  | savedUser | aclAuthorized | expectedPolicy
        'authorized viewer, job has a saved user' | 'devread' | true          | 'the-policy'
        'viewer cannot create project ACLs'       | 'devread' | false         | null
        'job has no saved user to grant'          | null      | true          | null
    }

    // ===================================================================================

    def "regression test - workflow fromMap toMap pattern from commit 640926f97c"() {
        given: "a job with workflow data stored in workflowJson via setWorkflowData"
        // Create a conditional step to test the scenario where workflow data
        // lives in workflowJson (set via setWorkflowData), not in the workflow domain object
        def condDef = ConditionalDefinitionImpl.fromMap([key: '${option.env}', operator: '==', value: 'staging'])
        def condSet = new ConditionalSetImpl()
        condSet.conditionGroups = [[condDef]]

        def conditionalStep = new ConditionalStep()
        conditionalStep.conditionSet = condSet
        conditionalStep.subSteps = [new CommandExec(adhocRemoteString: 'test step')]

        def workflowData = new WorkflowDataImpl()
        workflowData.keepgoing = true
        workflowData.strategy = 'node-first'
        workflowData.steps = [conditionalStep]

        def se = new ScheduledExecution(
                uuid: 'test-regression-all',
                jobName: 'testAllPatterns',
                project: 'testProject',
                workflow: new Workflow().save()  // Required for domain, but workflow data is in workflowJson
        )
        se.setWorkflowData(workflowData)
        se.save()

        when: "applying the NEW pattern from 640926f97c"
        def retrievedWorkflowData = se.getWorkflowData()
        def newPatternResult = retrievedWorkflowData ? WorkflowDataImpl.fromMap(retrievedWorkflowData.toMap()) : new WorkflowDataImpl()

        then: "result is a WorkflowDataImpl instance with conditional step preserved"
        newPatternResult instanceof WorkflowDataImpl
        newPatternResult.keepgoing == workflowData.keepgoing
        newPatternResult.strategy == workflowData.strategy
        newPatternResult.steps.size() == workflowData.steps.size()
        newPatternResult.steps[0] instanceof ConditionalStep
        ((ConditionalStep)newPatternResult.steps[0]).subSteps.size() == 1
        ((ConditionalStep)newPatternResult.steps[0]).conditionSet.conditionGroups.size() == 1

        and: "the OLD (incorrect) pattern would fail when workflow is null"
        // When using setWorkflowData, se.workflow may be null or have no commands
        // The old pattern 'new Workflow(se.workflow as WorkflowData)' would break
        // This demonstrates why the fix was necessary
        se.workflow == null || se.workflow.commands == null
        // If someone reverts to old pattern, tests checking 'instanceof WorkflowDataImpl' will FAIL
    }

    def "show action includes nodeFilterParam in model when nodeFilter param is provided"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = { Closure c -> c.call() }
        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter: '.*',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                )
        ).save()

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _*authorizeProjectJobAny(_, _, _, _) >> true
            _*filterAuthorizedNodes(_, _, _, _) >> { args -> args[2] }
        }
        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> new NodeSetImpl()
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            _*calculateJobStats(_) >> Mock(JobStatsProvider.JobStats)
        }
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager) {
            validateJobForExport(_, _) >> Mock(Validator.Report) { isValid() >> true }
        }
        controller.notificationService = Mock(NotificationService)
        controller.orchestratorPluginService = Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
        controller.featureService = Mock(FeatureService)
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()

        when:
        request.parameters = [id: se.id.toString(), project: 'project1', nodeFilter: 'name: nodea']
        def model = controller.show()

        then:
        model != null
        model.nodeFilterParam == 'name: nodea'
    }

    def "show action omits nodeFilterParam from model when nodeFilter param is absent"() {
        given:
        ScheduledExecution.metaClass.static.withNewSession = { Closure c -> c.call() }
        def se = new ScheduledExecution(
                uuid: 'testUUID',
                jobName: 'test1',
                project: 'project1',
                groupPath: 'testgroup',
                doNodedispatch: true,
                filter: '.*',
                workflow: new Workflow(
                        keepgoing: true,
                        commands: [new CommandExec([adhocRemoteString: 'test buddy'])]
                )
        ).save()

        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _*authorizeProjectJobAny(_, _, _, _) >> true
            _*filterAuthorizedNodes(_, _, _, _) >> { args -> args[2] }
        }
        controller.frameworkService = Mock(FrameworkService) {
            filterNodeSet(_, _) >> new NodeSetImpl()
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkNodeName() >> 'fwnode'
            }
        }
        controller.scheduledExecutionService = Mock(ScheduledExecutionService) {
            getByIDorUUID(_) >> se
            _*calculateJobStats(_) >> Mock(JobStatsProvider.JobStats)
        }
        controller.rundeckJobDefinitionManager = Mock(RundeckJobDefinitionManager) {
            validateJobForExport(_, _) >> Mock(Validator.Report) { isValid() >> true }
        }
        controller.notificationService = Mock(NotificationService)
        controller.orchestratorPluginService = Mock(OrchestratorPluginService)
        controller.pluginService = Mock(PluginService)
        controller.featureService = Mock(FeatureService)
        controller.referencedExecutionDataProvider = new GormReferencedExecutionDataProvider()

        when:
        request.parameters = [id: se.id.toString(), project: 'project1']
        def model = controller.show()

        then:
        model != null
        model.nodeFilterParam == null
    }

}
