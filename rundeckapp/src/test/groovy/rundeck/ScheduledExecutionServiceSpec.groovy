package rundeck

import com.dtolabs.rundeck.core.authorization.AuthContext
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.NodeSetImpl
import com.dtolabs.rundeck.core.jobs.JobLifecycleComponentException
import com.dtolabs.rundeck.core.jobs.JobPersistEvent
import grails.testing.gorm.DataTest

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

//import grails.test.GrailsUnitTestCase

import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.app.components.RundeckJobDefinitionManager
import org.rundeck.app.components.jobs.ImportedJob
import rundeck.services.FrameworkService
import rundeck.services.JobLifecycleComponentService
import rundeck.services.OldJob
import rundeck.services.ScheduledExecutionService
import spock.lang.Specification

import static org.junit.Assert.*

/*
* rundeck.ScheduledExecutionServiceTests.java
*
* User: Greg Schueler <a href="mailto:greg@dtosolutions.com">greg@dtosolutions.com</a>
* Created: Jul 29, 2010 4:38:24 PM
* $Id$
*/

public class ScheduledExecutionServiceSpec extends Specification implements DataTest {

    def setupSpec() { mockDomains ScheduledExecution, Workflow,CommandExec }

    void runBeforeSave(){
        when:
        def scheduledExecution = new ScheduledExecution(jobName:'test1',groupPath:'group1', project:'aproject')
        ScheduledExecutionService service = new ScheduledExecutionService()
        def authContext = Mock(UserAndRolesAuthContext)
        service.frameworkService = Mock(FrameworkService)
        def fwknode = new NodeEntryImpl('fwknode')
        def filtered = new NodeSetImpl([fwknode: fwknode])
        service.frameworkService.filterAuthorizedNodes('aproject', new HashSet<String>(Arrays.asList("read", "run")), _, _) >> filtered
        def result = service.runBeforeSave(scheduledExecution, authContext)
        then:
        assertEquals result, [success: true, scheduledExecution: scheduledExecution]
    }

    void runBeforeSaveWithException(){
        when:
        def scheduledExecution = new ScheduledExecution(jobName:'test1',groupPath:'group1', project:'aproject')
        ScheduledExecutionService service = new ScheduledExecutionService()
        def authContext = Mock(UserAndRolesAuthContext)
        service.frameworkService = Mock(FrameworkService)
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService){
            beforeJobSave(_, _) >> {throw new JobLifecycleComponentException("message from life cycle plugin")}
        }
        def fwknode = new NodeEntryImpl('fwknode')
        def filtered = new NodeSetImpl([fwknode: fwknode])
        service.frameworkService.filterAuthorizedNodes('aproject', new HashSet<String>(Arrays.asList("read", "run")), _, _) >> filtered
        def result = service.runBeforeSave(scheduledExecution, authContext)
        then:
        assertEquals result, [success: false, scheduledExecution: scheduledExecution, error: "message from life cycle plugin"]
    }

    void runBeforeSavePassesJobExecutionSettings(){
        given:
        def scheduledExecution = new ScheduledExecution(
                jobName: 'test1',
                groupPath: 'group1',
                project: 'aproject',
                timeout: '2h30m',
                retry: '3',
                doNodedispatch: dispatch,
                nodeThreadcountDynamic: '${option.threads}',
                multipleExecutions: true,
                maxMultipleExecutions: '5'
        )
        ScheduledExecutionService service = new ScheduledExecutionService()
        def authContext = Mock(UserAndRolesAuthContext) {
            getUsername() >> 'admin'
        }
        service.frameworkService = Mock(FrameworkService)
        service.jobLifecycleComponentService = Mock(JobLifecycleComponentService)
        service.frameworkService.filterAuthorizedNodes('aproject', new HashSet<String>(Arrays.asList("read", "run")), _, _) >> new NodeSetImpl()

        when:
        def result = service.runBeforeSave(scheduledExecution, authContext)

        then:
        1 * service.jobLifecycleComponentService.beforeJobSave('aproject', { JobPersistEvent evt ->
            evt.jobName == 'test1' &&
            evt.userName == 'admin' &&
            evt.timeout == '2h30m' &&
            evt.retry == '3' &&
            evt.nodeThreadcount == expected &&
            evt.multipleExecutions &&
            evt.maxMultipleExecutions == '5'
        }) >> null
        result.success

        where:
        dispatch | expected
        true     | '${option.threads}'
        false    | null
    }

    void "Job gets persisted if the scheduling is changed"(){
        when:
        def scheduledExecution = new ScheduledExecution(id: 1, jobName:'testScheduling',groupPath:'group1', project:'test', dayOfWeek: "1")
        scheduledExecution.save()
        ImportedJob<ScheduledExecution> importedJob =  new RundeckJobDefinitionManager.ImportedJobDefinition(job: scheduledExecution, associations:  null)
        importedJob.job.dayOfWeek = "2"
        FrameworkService frameworkService = Mock(FrameworkService){
            it.isClusterModeEnabled() >> false
        }
        OldJob mockedOldJob = Mock(OldJob){
            it.wasRenamed(_) >> false
            it.schedulingWasChanged(_) >> true
        }
        ScheduledExecutionService service = Mock(ScheduledExecutionService){
            it.validateJobDefinition(_) >> false
            it.runBeforeSave(_,_) >> [success: true]
            it.saveComponents(_,_) >> [success: true]
            // Removed: it.rundeckJobDefinitionManager.waspersisted(_,_) >> true
            // That stubbed a chained call on a *field* of the mock, not a method on it. The field
            // is null on a Spock Mock, so the stub never took effect -- it silently did nothing.
            // Spock's MockitoMockMaker now NPEs on the null target instead of ignoring it.
        }
        def authContext = Mock(UserAndRolesAuthContext)
        service._dosaveupdated([:],importedJob,mockedOldJob,authContext,[method: "update", user: "admin", change: "modify"],false)

        then:
        ScheduledExecution.findById(scheduledExecution.id).dayOfWeek == "2"
    }

    void testGetNodes(){
        when:
        def schedlist = new ScheduledExecution(jobName:'test1',groupPath:'group1', project:'aproject')
        ScheduledExecutionService service = new ScheduledExecutionService()
        def authContext = Mock(AuthContext)
        def fwknode = new NodeEntryImpl('fwknode')
        def filtered = new NodeSetImpl([fwknode: fwknode])
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
            1 * filterAuthorizedNodes('aproject', null, _, _) >> filtered
        }

        def result = service.getNodes(schedlist, null, authContext)
        then:
        assertEquals result, filtered
    }

    void testGetNodesWithActions(){
        when:
        def schedlist = new ScheduledExecution(jobName:'test1',groupPath:'group1', project:'aproject')
        ScheduledExecutionService service = new ScheduledExecutionService()
        def authContext = Mock(AuthContext)
        def fwknode = new NodeEntryImpl('fwknode')
        def filtered = new NodeSetImpl([fwknode: fwknode])
        service.frameworkService = Mock(FrameworkService)
        service.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor){
            1 * filterAuthorizedNodes('aproject', _ , _, _) >> filtered
        }
        def result = service.getNodes(schedlist, null, authContext, new HashSet<String>(Arrays.asList("read")))
        then:
        assertEquals result, filtered
    }

    public void testGetGroups(){
        when:
            ScheduledExecution job1 = new ScheduledExecution(
                jobName: 'test1',
                project: "proj1",
                groupPath: 'group1',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(keepgoing: true, commands:
                    [new CommandExec([adhocRemoteString: 'test buddy'])]),
                serverNodeUUID: null,
                scheduled: true
            )
            assertTrue(job1.validate())
            assertNotNull(job1.save())
            ScheduledExecution job2 = new ScheduledExecution(
                jobName: 'test2',
                project: "proj1",
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(keepgoing: true, commands:
                    [new CommandExec([adhocRemoteString: 'test buddy'])]),
                serverNodeUUID: null,
                scheduled: true
            )
            assertTrue(job2.validate())
            assertNotNull(job2.save())

        ScheduledExecutionService test = new ScheduledExecutionService()
        test.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor){
            _ * authResourceForJob(_) >> {
                [type: 'job', name: it[0].jobName, group: it[0].groupPath ?: '']
            }
            _*authorizeProjectResources(*_)>>{fwk,Set resset,actionset,proj->
                assertEquals 2,resset.size()
                def list = resset.sort{a,b->a.name<=>b.name}
                assertEquals([type:'job',name:'test1',group:'group1'],list[0])
                assertEquals([type:'job',name:'test2',group:''],list[1])

                assertEquals 1,actionset.size()
                assertEquals 'read',actionset.iterator().next()

                assertEquals 'proj1',proj

                return [[authorized:true,resource:list[0]],[authorized:false,resource:list[1]]]
            }
        }
        def result=test.getGroups("proj1",null)
        then:
        assertEquals 1,result.size()
        assertEquals 1,result['group1']

    }

    void testBlah() {
        when:
        def (ScheduledExecution job1, String serverUUID2, ScheduledExecution job2, ScheduledExecution job3,
        String serverUUID) = setupTestClaimScheduledJobs()
        ScheduledExecutionService testService = new ScheduledExecutionService()

        then:
        assertEquals(null, job1.serverNodeUUID)
        assertEquals(serverUUID2, job2.serverNodeUUID)
        assertEquals(null, job3.serverNodeUUID)

        when:
        job1.serverNodeUUID=serverUUID
        then:
        assertNotNull(job1.save(flush: true))

        when:
        job1 = ScheduledExecution.get(job1.id)

        then:
        assertEquals(serverUUID, job1.serverNodeUUID)
    }

    private List setupTestClaimScheduledJobs() {

        def serverUUID = UUID.randomUUID().toString()
        def serverUUID2 = UUID.randomUUID().toString()
        ScheduledExecution job1 = new ScheduledExecution(
                jobName: 'blue',
                project: 'AProject',
                groupPath: 'some/where',
                description: 'a job',
                argString: '-a b -c d',
                workflow: new Workflow(keepgoing: true, commands:
                        [new CommandExec([adhocRemoteString: 'test buddy'])]),
                serverNodeUUID: null,
                scheduled: true
        )
        assertTrue(job1.validate())
        assertNotNull(job1.save())
        ScheduledExecution job2 = new ScheduledExecution(
                jobName: 'blue2',
                project: 'AProject2',
                groupPath: 'some/where2',
                description: 'a job2',
                argString: '-a b -c d2',
                workflow: new Workflow(keepgoing: true, commands:
                        [new CommandExec([adhocRemoteString: 'test buddy2'])]),
                serverNodeUUID: serverUUID2,
                scheduled: true
        )
        assertTrue(job2.validate())
        assertNotNull(job2.save())
        ScheduledExecution job3 = new ScheduledExecution(
                jobName: 'blue2',
                project: 'AProject2',
                groupPath: 'some/where2',
                description: 'a job2',
                argString: '-a b -c d2',
                workflow: new Workflow(keepgoing: true, commands:
                        [new CommandExec([adhocRemoteString: 'test buddy2'])]),
                scheduled: false,
        )
        assertTrue(job3.validate())
        assertNotNull(job3.save())
        [job1, serverUUID2, job2, job3, serverUUID]
    }

    public void testValidateWorkflow() {
        when:
        ScheduledExecutionService testService = new ScheduledExecutionService()

        def cmdExecProps = [adhocRemoteString: 'test buddy2']
        def jobrefWorkflowStepProps = [jobName: "name", jobGroup: "group"]
        def jobrefNodeStepProps = [jobName: "name2", jobGroup: "group2", nodeStep: true]
        def pluginNodeStepProps = [type: 'plug1', nodeStep: true,]
        def pluginWorkflowStepProps = [type: 'plug1', nodeStep: false]

        //simple
        assertValidateWorkflow([new CommandExec(cmdExecProps)], testService, true)

        //exec step cannot have a workflow step jobref error handler
        assertValidateWorkflow(
                [new CommandExec(cmdExecProps + [errorHandler: new JobExec(jobrefWorkflowStepProps)])],
                testService, false)

        //exec step can have a job ref (node step) error handler
        assertValidateWorkflow(
                [new CommandExec(cmdExecProps + [errorHandler: new JobExec(jobrefNodeStepProps)])],
                testService, true)

        //exec step cannot have a workflow step plugin error handler
        assertValidateWorkflow(
                [new CommandExec(cmdExecProps + [errorHandler: new PluginStep(pluginWorkflowStepProps)])],
                testService, false)

        //exec step can have a node step plugin error handler
        assertValidateWorkflow(
                [new CommandExec(cmdExecProps + [errorHandler: new PluginStep(pluginNodeStepProps)])],
                testService, true)

        //node step plugin cannot have a workflow step error handler
        assertValidateWorkflow(
                [new PluginStep(pluginNodeStepProps + [errorHandler: new JobExec(jobrefWorkflowStepProps)])],
                testService, false)

        //workflow step plugin can have a workflow step error handler
        assertValidateWorkflow(
                [new PluginStep(pluginWorkflowStepProps + [ errorHandler: new JobExec(jobrefWorkflowStepProps)])],
                testService, true)

        //job ref(workflow step) can have another as error handler
        assertValidateWorkflow(
                [new JobExec(jobrefWorkflowStepProps + [ errorHandler: new JobExec(jobrefWorkflowStepProps)])],
                testService, true)

        //job ref(workflow step) can have a plugin workflow step handler
        assertValidateWorkflow(
                [new JobExec(jobrefWorkflowStepProps + [ errorHandler: new PluginStep(pluginWorkflowStepProps)])],
                testService, true)

        //job ref(workflow step) can have a node step plugin erro handler
        assertValidateWorkflow(
                [new JobExec(jobrefWorkflowStepProps + [ errorHandler: new PluginStep(pluginNodeStepProps)])],
                testService, true)

        then:
        // the asserts above validate the test
        1 == 1

    }

    private void assertValidateWorkflow(List<WorkflowStep> commands, ScheduledExecutionService testService, boolean valid) {
        def workflow = new Workflow(keepgoing: true, commands: commands, strategy: 'node-first')
        ScheduledExecution scheduledExecution = new ScheduledExecution(
                jobName: 'blue2',
                project: 'AProject2',
                groupPath: 'some/where2',
                description: 'a job2',
                argString: '-a b -c d2',
                workflow: workflow,
                scheduled: false,
        )
        assert valid == testService.validateWorkflow(workflow, scheduledExecution)
        assert !valid == scheduledExecution.hasErrors()
        assert !valid == scheduledExecution.errors.hasFieldErrors('workflow')
        assert !valid == workflow.commands[0].hasErrors()
        assert !valid == workflow.commands[0].errors.hasFieldErrors('errorHandler')
    }
}
