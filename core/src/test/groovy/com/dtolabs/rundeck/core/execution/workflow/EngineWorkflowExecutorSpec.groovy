package com.dtolabs.rundeck.core.execution.workflow

import com.dtolabs.rundeck.core.Constants
import com.dtolabs.rundeck.core.NodesetEmptyException
import com.dtolabs.rundeck.core.common.BaseFrameworkExecutionServices
import com.dtolabs.rundeck.core.common.Framework
import com.dtolabs.rundeck.core.common.FrameworkProject
import com.dtolabs.rundeck.core.common.IExecutionProviders
import com.dtolabs.rundeck.core.common.INodeEntry
import com.dtolabs.rundeck.core.common.INodeSet
import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.ServiceSupport
import com.dtolabs.rundeck.core.execution.ExecutionContext
import com.dtolabs.rundeck.core.execution.BaseExecutionItem
import com.dtolabs.rundeck.core.execution.ExecutionContextImpl
import com.dtolabs.rundeck.core.execution.ExecutionListener
import com.dtolabs.rundeck.core.execution.ExecutionListenerOverride
import com.dtolabs.rundeck.core.execution.ExecutionService
import com.dtolabs.rundeck.core.execution.ExecutionServiceImpl
import com.dtolabs.rundeck.core.execution.FailedNodesListener
import com.dtolabs.rundeck.core.execution.StepExecutionItem
import com.dtolabs.rundeck.core.execution.dispatch.Dispatchable
import com.dtolabs.rundeck.core.execution.dispatch.DispatcherResult
import com.dtolabs.rundeck.core.execution.dispatch.NodeDispatcher
import com.dtolabs.rundeck.core.execution.service.FileCopier
import com.dtolabs.rundeck.core.execution.service.NodeExecutor
import com.dtolabs.rundeck.core.execution.service.NodeExecutorResult
import com.dtolabs.rundeck.core.execution.workflow.steps.FailureReason
import com.dtolabs.rundeck.core.execution.workflow.steps.StepException
import com.dtolabs.rundeck.core.execution.workflow.steps.StepExecutionResult
import com.dtolabs.rundeck.core.execution.workflow.steps.StepExecutionResultImpl
import com.dtolabs.rundeck.core.execution.workflow.steps.StepExecutor
import com.dtolabs.rundeck.core.execution.workflow.steps.StepFailureReason
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepExecutor
import com.dtolabs.rundeck.core.plugins.configuration.Validator
import com.dtolabs.rundeck.core.rules.Condition
import com.dtolabs.rundeck.core.rules.RuleEngine
import com.dtolabs.rundeck.core.rules.Rules
import com.dtolabs.rundeck.core.rules.StateObj
import com.dtolabs.rundeck.core.rules.States
import com.dtolabs.rundeck.core.rules.StateWorkflowSystem
import com.dtolabs.rundeck.core.rules.WorkflowSystemEvent
import com.dtolabs.rundeck.core.rules.WorkflowSystemEventType
import com.dtolabs.rundeck.core.execution.workflow.engine.StepCallable
import com.dtolabs.rundeck.core.execution.workflow.state.ExecutionState
import com.dtolabs.rundeck.core.execution.workflow.state.StepIdentifier
import com.dtolabs.rundeck.core.execution.workflow.state.StepStateChange
import com.dtolabs.rundeck.core.execution.workflow.state.WorkflowExecutionStateListenerAdapter
import com.dtolabs.rundeck.core.execution.workflow.state.WorkflowStateListener
import com.dtolabs.rundeck.core.execution.workflow.engine.StepOperation
import com.dtolabs.rundeck.core.rules.WorkflowEngineBuilder
import com.dtolabs.rundeck.core.rules.WorkflowSystem
import com.dtolabs.rundeck.core.rules.Workflows
import com.dtolabs.rundeck.core.tools.AbstractBaseTest
import spock.lang.Specification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Created by greg on 5/18/16.
 */
class EngineWorkflowExecutorSpec extends Specification {
    public static final String PROJECT_NAME = 'EngineWorkflowExecutorSpec'
    Framework framework
    FrameworkProject testProject
    ServiceSupport serviceSupport
    ExecutionServiceImpl executionServiceImpl


    def setup() {
        serviceSupport=new ServiceSupport()
        def services = new BaseFrameworkExecutionServices()
        serviceSupport.setExecutionServices(services)

        executionServiceImpl = new ExecutionServiceImpl()

        IExecutionProviders frameworkPlugins = Mock(IExecutionProviders) {
            _ * getStepExecutorForItem(_, _) >> Mock(StepExecutor)
            _ * getFileCopierForNodeAndProject(_, _) >> Mock(FileCopier)
            _ * getNodeDispatcherForContext(_) >> Mock(NodeDispatcher)
            _ * getNodeExecutorForNodeAndProject(_, _) >> Mock(NodeExecutor)
            _ * getNodeStepExecutorForItem(_, _) >> Mock(NodeStepExecutor)
        }
        executionServiceImpl.setExecutionProviders(frameworkPlugins)
        serviceSupport.executionService = executionServiceImpl
        framework = AbstractBaseTest.createTestFramework(serviceSupport)
        services.setFramework(framework)
        testProject = framework.getFrameworkProjectMgr().createFrameworkProject(PROJECT_NAME)
    }

    def teardown() {
        framework.getFrameworkProjectMgr().removeFrameworkProject(PROJECT_NAME)
    }

    static class TestWorkflowStrategy implements WorkflowStrategy {
        @Override
        int getThreadCount() {
            return 0
        }

        @Override
        void setup(final RuleEngine ruleEngine, final StepExecutionContext context, final IWorkflow workflow) {

        }

        @Override
        Validator.Report validate(final IWorkflow workflow) {
            return null
        }

        @Override
        WorkflowStrategyProfile getProfile() {
            return null
        }
    }

    static class TestSuccessStepExecutor implements StepExecutor {
        @Override
        boolean isNodeDispatchStep(final StepExecutionItem item) {
            return false
        }

        @Override
        StepExecutionResult executeWorkflowStep(
            final StepExecutionContext executionContext,
            final StepExecutionItem item
        ) throws StepException {
            new StepExecutionResultImpl()
        }
    }
    def "basic success"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        serviceSupport.executionService = Mock(ExecutionService){
            1 * executeStep(_,_)>>Mock(StepExecutionResult){
                isSuccess()>>true
            }
        }
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        def context = Mock(StepExecutionContext) {
            _*getExecutionListener() >> Mock(ExecutionListener){
                createOverride()>>Mock(ExecutionListenerOverride)
            }
            _ * getNodes() >> Mock(INodeSet) {
                _ * getNodes() >> {
                return     [new NodeEntryImpl("set1node1")]
                }
            }
            _*getWorkflowExecutionListener() >> new NoopWorkflowExecutionListener()
            _*getFrameworkProject() >> PROJECT_NAME
            _*getFramework() >> framework
            _*componentForType(_) >> Optional.empty()
            _*componentsForType(_) >> []
            _*useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success

    }

    def "build operations"() {
        given:
            def engine = new EngineWorkflowExecutor(framework)

            def state = States.mutable()
        when:
            def result = EngineWorkflowExecutor.buildOperations(
                engine,
                Mock(StepExecutionContext){
                    getStepNumber() >> 1
                },
                Mock(WorkflowExecutionItem),
                Mock(IWorkflow){
                    _ * getCommands()>>[
                        Mock(StepExecutionItem),
                        Mock(StepExecutionItem)
                    ]
                },
                Mock(WorkflowExecutionListener),
                Mock(RuleEngine){
                    2 * addRule(_)
                },
                state,
                Mock(WorkflowStrategyProfile){
                    1 * getInitialStateForStep(1,_,true)>>States.state([:])
                    1 * getStartConditionsForStep(_,1,true)>>[].toSet()
                    1 * getSkipConditionsForStep(_,1,true)>>[].toSet()
                    1 * getInitialStateForStep(2,_,false)>>States.state([:])
                    1 * getStartConditionsForStep(_,2,false)>>[].toSet()
                    1 * getSkipConditionsForStep(_,2,false)>>[].toSet()
                },
                Mock(EngineWorkflowExecutor.LogOut)
            )
        then:
            result.size() == 2
            result.every {
                it.stepNum > 0
            }
    }

    def "basic success on empty node filter"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        Map dataContext = new HashMap<String, Map<String, String>>()
        Map nodeSettings = new HashMap<String, String>()
        nodeSettings.put("successOnEmptyNodeFilter", "true")
        dataContext.put("job", nodeSettings)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Mock(ExecutionListener){
                createOverride()>>Mock(ExecutionListenerOverride)
            }
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList()
            }
            getWorkflowExecutionListener() >> new NoopWorkflowExecutionListener()
            getFrameworkProject() >> PROJECT_NAME
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
            getDataContext() >> dataContext
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success

    }

    def "basic fail on empty node filter"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        Map dataContext = new HashMap<String, Map<String, String>>()
        Map nodeSettings = new HashMap<String, String>()
        nodeSettings.put("successOnEmptyNodeFilter", "false")
        dataContext.put("job", nodeSettings)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Mock(ExecutionListener){
                createOverride()>>Mock(ExecutionListenerOverride)
            }
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList()
            }
            getWorkflowExecutionListener() >> new NoopWorkflowExecutionListener()
            getFrameworkProject() >> PROJECT_NAME
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
            getDataContext() >> dataContext
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        !result.success
        result.exception instanceof NodesetEmptyException
        result.exception.message.contains("No matched nodes")

    }

    static class SkipProfile extends SequentialStrategyProfile {
        Map<Integer, Set<Condition>> skipConditions = [:]

        SkipProfile(final Map<Integer, Set<Condition>> skipConditions) {
            this.skipConditions = skipConditions
        }

        @Override
        Set<Condition> getSkipConditionsForStep(
                final WorkflowExecutionItem item,
                final int stepNum,
                final boolean isFirstStep
        )
        {
            skipConditions[stepNum]
        }
    }

    static class TestSkipProfileWorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new SkipProfile([(1): [({ StateObj state -> true } as Condition)] as Set])
        }
    }

    def "basic skip"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)

        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-skip-strategy', TestSkipProfileWorkflowStrategy)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getStepNumber() >> 1
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-skip-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success
        result.resultSet.size() == 0

    }

    /** Profile whose step 2 has a start condition that is never met, so step 2 never starts. */
    static class NeverStartProfile extends SequentialStrategyProfile {
        @Override
        Set<Condition> getStartConditionsForStep(
                final WorkflowExecutionItem item,
                final int stepNum,
                final boolean isFirstStep
        )
        {
            stepNum == 2 ? [({ StateObj state -> false } as Condition)] as Set : super.
                getStartConditionsForStep(item, stepNum, isFirstStep)
        }
    }

    /** Strategy that uses {@link NeverStartProfile}. */
    static class TestNeverStartWorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new NeverStartProfile()
        }
    }

    /**
     * Build a mocked step execution context for the skip tests
     *
     * @param wfListener workflow listener that receives skip and begin callbacks
     * @param listener execution listener that receives the log output, a stub by default
     * @return mocked context with one node
     */
    private StepExecutionContext skipTestContext(
            WorkflowExecutionListener wfListener,
            ExecutionListener listener = Stub(ExecutionListener)
    ) {
        Mock(StepExecutionContext) {
            getExecutionListener() >> listener
            getWorkflowExecutionListener() >> wfListener
            getNodes() >> Mock(INodeSet) {
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getStepNumber() >> 1
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
    }

    def "a step skipped by the engine is reported to the workflow listener"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-skip-strategy', TestSkipProfileWorkflowStrategy)
        def wfListener = Mock(WorkflowExecutionListener)
        def listener = Mock(ExecutionListener)
        def stepItem = Mock(StepExecutionItem) {
            getType() >> 'blah'
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [stepItem]
                getStrategy() >> 'test-skip-strategy'
            }
        }

        when:
        def result = engine.executeWorkflowImpl(skipTestContext(wfListener, listener), item)

        then:
        result.success
        1 * wfListener.skipWorkflowItem(1, stepItem)
        0 * wfListener.beginWorkflowItem(_, _)

        and: "the skip is logged at debug level as a skip, not as a step that never started"
        1 * listener.log(Constants.DEBUG_LEVEL, { it.contains('Step [1] skipped: skip condition met') })
        0 * listener.log(_, { it.contains('never started') })
        _ * listener.log(_, _)
    }

    /** Step item reporting itself as sub-step 1 of conditional step 2 */
    static class ConditionalSubStepItem extends BaseExecutionItem implements HasParentStepContext {
        @Override
        String getType() { 'blah' }

        @Override
        int getParentStepNumber() { 2 }

        @Override
        int getSubStepNumber() { 1 }

        @Override
        int getLogicalStepNumber() { 2 }
    }

    def "a conditional sub-step skipped by the engine is reported under its hierarchical id"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-skip-strategy', TestSkipProfileWorkflowStrategy)
        def stateEvents = []
        def stateListener = [
                stepStateChanged: { StepIdentifier id, StepStateChange change, Date when ->
                    stateEvents << [id.context*.step, change.stepState.executionState]
                },
        ] as WorkflowStateListener
        def adapter = new WorkflowExecutionStateListenerAdapter([stateListener])
        def subStep = new ConditionalSubStepItem()
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [subStep]
                getStrategy() >> 'test-skip-strategy'
            }
        }

        when:
        def result = engine.executeWorkflowImpl(skipTestContext(adapter, Stub(ExecutionListener)), item)

        then: "the skip reaches the adapter as step 2/1, not as the flat engine step 1"
        result.success
        stateEvents == [[[2, 1], ExecutionState.SKIPPED]]
    }

    /** Strategy that skips step 2 unless step 1 failed, using a composed {@code NOT} condition. */
    static final class TestSkip2NotFailedWorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new SkipProfile(
                [(2): Rules.conditionSet(
                    Condition.not(
                        Rules.equalsCondition('step.1.state', 'failed')
                    )
                )]
            )
        }
    }

    def "the skip log describes a composed condition without lambda text"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-skip2-strategy', TestSkip2NotFailedWorkflowStrategy)
        def listener = Mock(ExecutionListener)
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) { getType() >> 'blah' },
                        Mock(StepExecutionItem) { getType() >> 'blah' }
                ]
                getStrategy() >> 'test-skip2-strategy'
            }
        }
        def messages = []

        when:
        engine.executeWorkflowImpl(skipTestContext(Mock(WorkflowExecutionListener), listener), item)

        then:
        _ * listener.log(_, _) >> { level, msg -> messages << msg }
        def skipLine = messages.find { it.contains('Step [2] skipped') }
        skipLine != null
        skipLine.contains('skip condition met: ')
        skipLine.contains('NOT ')
        !skipLine.contains('Lambda')
    }

    def "a step that was never started is not reported as skipped"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        framework.getStepExecutionService().registerClass('blah', TestSuccessStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-never-strategy', TestNeverStartWorkflowStrategy)
        def wfListener = Mock(WorkflowExecutionListener)
        def listener = Mock(ExecutionListener)
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) { getType() >> 'blah' },
                        Mock(StepExecutionItem) { getType() >> 'blah' }
                ]
                getStrategy() >> 'test-never-strategy'
            }
        }

        when:
        engine.executeWorkflowImpl(skipTestContext(wfListener, listener), item)

        then: "step 1 ran, step 2's start conditions were never met, and nothing was reported skipped"
        1 * wfListener.beginWorkflowItem(1, _)
        0 * wfListener.beginWorkflowItem(2, _)
        0 * wfListener.skipWorkflowItem(_, _)

        and: "step 2 is logged as a warning that it never started, not as skipped"
        1 * listener.log(Constants.WARN_LEVEL, { it.contains('Step [2] never started: start conditions not met') })
        0 * listener.log(_, { it.contains('skipped: skip condition met') })
        _ * listener.log(_, _)
    }

    def "createSkipNotifier ignores other events and unknown operations"() {
        given:
        def op = new StepOperation(
                2, 'two', Mock(StepCallable) { getStepItem() >> Mock(StepExecutionItem) },
                null, null, [] as Set, [] as Set, null
        )
        def wfListener = Mock(WorkflowExecutionListener)
        def notifier = EngineWorkflowExecutor.createSkipNotifier([op] as Set, wfListener)
        def eventFor = { WorkflowSystemEventType type, String identity ->
            [
                    getEventType: { -> type },
                    getMessage  : { -> 'msg' },
                    getData     : { -> [getIdentity: { -> identity }] as StateWorkflowSystem.OperationEvent }
            ] as WorkflowSystemEvent
        }

        when:
        notifier.onEvent(eventFor(WorkflowSystemEventType.WillRunOperation, op.identity))
        notifier.onEvent(eventFor(WorkflowSystemEventType.WillSkipOperation, '[99]unknown'))

        then:
        0 * wfListener.skipWorkflowItem(_, _)
        !op.didSkip

        when:
        notifier.onEvent(eventFor(WorkflowSystemEventType.WillSkipOperation, op.identity))

        then:
        1 * wfListener.skipWorkflowItem(2, _)
        op.didSkip
    }

    def "createSkipNotifier keeps the first operation when identities are duplicated"() {
        given: "two operations that share an identity, each with its own step item"
        def firstItem = Mock(StepExecutionItem)
        def secondItem = Mock(StepExecutionItem)
        def mk = { StepExecutionItem stepItem ->
            new StepOperation(
                    2, 'two', Mock(StepCallable) { getStepItem() >> stepItem },
                    null, null, [] as Set, [] as Set, null
            )
        }
        def first = mk(firstItem)
        def second = mk(secondItem)
        def wfListener = Mock(WorkflowExecutionListener)
        //ordered, so "first" is well defined
        def notifier = EngineWorkflowExecutor.createSkipNotifier([first, second] as LinkedHashSet, wfListener)
        def skipEvent = [
                getEventType: { -> WorkflowSystemEventType.WillSkipOperation },
                getMessage  : { -> 'msg' },
                getData     : { -> [getIdentity: { -> first.identity }] as StateWorkflowSystem.OperationEvent }
        ] as WorkflowSystemEvent

        when:
        notifier.onEvent(skipEvent)

        then: "only the first of the duplicates is reported and marked skipped"
        first.identity == second.identity
        1 * wfListener.skipWorkflowItem(2, firstItem)
        0 * wfListener.skipWorkflowItem(_, secondItem)
        first.didSkip
        !second.didSkip
    }

    def "composed conditions describe themselves instead of printing lambdas"() {
        given:
        def a = Rules.equalsCondition('a', '1')
        def b = Rules.equalsCondition('b', '2')

        expect:
        Condition.and(a, b).toString() == "(${a} AND ${b})"
        Condition.or([a, b]).toString() == "(${a} OR ${b})"
        Condition.not(a).toString() == "NOT ${a}"
        !Condition.and(a, b).toString().contains('Lambda')
    }

    static final class TestSkip3NotFailedWorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new SkipProfile(
                [(3): Rules.conditionSet(
                    Condition.not(
                        Rules.equalsCondition('step.1.state', 'failed')
                    )
                )]
            )
        }
    }

    def "skip after success"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)

        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestSuccessStepExecutor()
            _ * getStepExecutorForItem({ it.type=='blah2' }, _) >> new TestSuccessStepExecutor()
        })
        framework.getWorkflowStrategyService().
            registerClass('test-skip-3-not-strategy', TestSkipProfileWorkflowStrategy)


        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getStepNumber() >> 1
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah2'
                        }
                ]
                getStrategy() >> 'test-skip-3-not-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success
        result.resultSet.size() == 2

    }

    static final class TestSkip3NotBothWorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new SkipProfile(
                (3): Rules.conditionSet(
                    Condition.not(
                        Condition.and(
                            Rules.equalsCondition('step.1.state', 'success'),
                            Rules.equalsCondition('step.2.state', 'success')
                        )
                    )
                )
            )
        }
    }
    /**
     * skip conditions will be generated as NOT (run conditions),
     * verify that skip condition does not create skip state prior to
     * the time the step should actually be evaluated
     * @return
     */
    def "run after 2 success"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)

        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestSuccessStepExecutor()
            _ * getStepExecutorForItem({ it.type=='blah2' }, _) >> new TestSuccessStepExecutor()
        })
        framework.getWorkflowStrategyService().
            registerClass('test-skip-3-not-both-strategy', TestSkip3NotBothWorkflowStrategy)



        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getStepNumber() >> 1
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah2'
                        }
                ]
                getStrategy() >> 'test-skip-3-not-both-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success
        result.resultSet.size() == 3

    }

    static final class TestSkip2NotSuccess1WorkflowStrategy extends TestWorkflowStrategy {
        @Override
        WorkflowStrategyProfile getProfile() {
            new SkipProfile(
                (2): Rules.conditionSet(
                    Condition.not(
                        Rules.equalsCondition('step.1.state', 'success')
                    )
                )
            )
        }
    }


    def "don't skip after success"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestSuccessStepExecutor()
            _ * getStepExecutorForItem({ it.type=='blah2' }, _) >> new TestSuccessStepExecutor()
        })
        framework.getWorkflowStrategyService().
            registerClass('test-skip-2-not-success-1-strategy', TestSkip2NotSuccess1WorkflowStrategy)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getStepNumber() >> 1
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah2'
                        }
                ]
                getStrategy() >> 'test-skip-2-not-success-1-strategy'
                isKeepgoing() >> true
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        result.success
        result.resultSet.size() == 2

    }

    static class MyReason implements FailureReason {
        String message;

        MyReason(final String message) {
            this.message = message
        }

        @Override
        String toString() {
            message
        }
    }

    static class TestBasicFailStepExecutor implements StepExecutor {
        @Override
        boolean isNodeDispatchStep(final StepExecutionItem item) {
            return false
        }

        @Override
        StepExecutionResult executeWorkflowStep(
            final StepExecutionContext executionContext,
            final StepExecutionItem item
        ) throws StepException {
            new StepExecutionResultImpl(null, new MyReason("test failure"), "a failure")
        }
    }
    static class TestStepExceptionStepExecutor implements StepExecutor {
        @Override
        boolean isNodeDispatchStep(final StepExecutionItem item) {
            return false
        }

        @Override
        StepExecutionResult executeWorkflowStep(
            final StepExecutionContext executionContext,
            final StepExecutionItem item
        ) throws StepException {
            throw new StepException("Script result code was: 1", new MyReason("NonZeroResultCode"), [resultCode: 1])
        }
    }

    def "step failure keeps failure data from a thrown StepException"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestStepExceptionStepExecutor()
        })
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }

        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        !result.success
        result.stepFailures[0].failureMessage == 'Script result code was: 1'
        result.stepFailures[0].failureData.resultCode == 1
    }

    def "updateStateWithStepResultData skips null failure data values"() {
        given:
        def state = States.mutable()

        when:
        EngineWorkflowExecutor.updateStateWithStepResultData(state, 1, [resultCode: 1, nullValue: null])

        then:
        noExceptionThrown()
        state.getState().get('step.1.result.resultCode') == '1'
        !state.getState().containsKey('step.1.result.nullValue')
    }

    def "basic failure"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestBasicFailStepExecutor()
        })
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        def context = Mock(StepExecutionContext) {
            getExecutionListener() >> Stub(ExecutionListener)
            getNodes() >> Mock(INodeSet){
                getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
            }
            getFrameworkProject() >> PROJECT_NAME
            getFramework() >> framework
            componentForType(_) >> Optional.empty()
            componentsForType(_) >> []
            useSingleComponentOfType(_) >> Optional.empty()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result = engine.executeWorkflowImpl(context, item)

        then:
        null != result
        !result.success
        !result.stepFailures[0].success
        result.stepFailures[0].failureReason.toString() == 'test failure'
        result.stepFailures[0].failureMessage == 'a failure'
    }

    class MyEngineBuilder extends WorkflowEngineBuilder {
        WorkflowSystem built;

        @Override
        WorkflowSystem build() {
            this.built = super.build()
            return built
        }
    }

    class LogListener implements ExecutionListener {
        @Override public void ignoreErrors(boolean ignore){}

        @Override
        void log(final int level, final String message) {
            println(message)
        }

        @Override
        void log(final int level, final String message, final Map eventMeta) {
            println(message)
        }

        @Override
        void event(final String eventType, final String message, final Map eventMeta) {

        }

        @Override
        FailedNodesListener getFailedNodesListener() {
            return null
        }

        @Override
        void beginNodeExecution(final ExecutionContext context, final String[] command, final INodeEntry node) {

        }

        @Override
        void finishNodeExecution(
                final NodeExecutorResult result,
                final ExecutionContext context,
                final String[] command,
                final INodeEntry node
        )
        {

        }

        @Override
        void beginNodeDispatch(final ExecutionContext context, final StepExecutionItem item) {

        }

        @Override
        void beginNodeDispatch(final ExecutionContext context, final Dispatchable item) {

        }

        @Override
        void finishNodeDispatch(
                final DispatcherResult result,
                final ExecutionContext context,
                final StepExecutionItem item
        )
        {

        }

        @Override
        void finishNodeDispatch(
                final DispatcherResult result,
                final ExecutionContext context,
                final Dispatchable item
        )
        {

        }

        @Override
        void beginFileCopyFileStream(final ExecutionContext context, final InputStream input, final INodeEntry node) {

        }

        @Override
        void beginFileCopyFile(final ExecutionContext context, final File input, final INodeEntry node) {

        }

        @Override
        void beginFileCopyScriptContent(final ExecutionContext context, final String input, final INodeEntry node) {

        }

        @Override
        void finishFileCopy(final String result, final ExecutionContext context, final INodeEntry node) {

        }

        @Override
        public void finishMultiFileCopy(String[] result, ExecutionContext context, INodeEntry node) {
        }

        @Override
        public void beginFileCopyFile(ExecutionContext context, List<File> input, INodeEntry node) {
        }

        @Override
        ExecutionListenerOverride createOverride() {
            return null
        }
    }
    class LogListenerThrowingException extends LogListener {
        @Override
        void log(final int level, final String message) {
            if(message.contains("OperationFailed")){
                throw new IllegalArgumentException("Some configuration issue");
            } else {
                super.log(level, message)
            }
        }
    }

    static CountDownLatch TestCountDownLatch =new CountDownLatch(1)
    static class TestAbortStepExecutor implements StepExecutor{
        @Override
        boolean isNodeDispatchStep(final StepExecutionItem item) {
            return false
        }

        @Override
        StepExecutionResult executeWorkflowStep(
            final StepExecutionContext executionContext,
            final StepExecutionItem item
        ) throws StepException {
            //will start after step 1
            println('-> 2 Starting...')
            //trigger thread interrupt
            TestCountDownLatch.countDown()
            try {
                Thread.sleep(20000)
                println('-> 2 Finishing...')
                new StepExecutionResultImpl()
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt()
                throw new StepException("interrupted", e, new MyReason("test"))
            }
        }
    }
    def "basic abort"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        def builder = new MyEngineBuilder()
        engine.setWorkflowSystemBuilderSupplier({->builder})
        TestCountDownLatch = new CountDownLatch(1)

        executionServiceImpl.setExecutionProviders(Mock(IExecutionProviders) {
            _ * getStepExecutorForItem({ it.type=='blah' }, _) >> new TestSuccessStepExecutor()
            _ * getStepExecutorForItem({ it.type=='blah2' }, _) >> new TestAbortStepExecutor()
        })
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)
        def logger = new LogListener()
        def nodeSet = Mock(INodeSet){
            getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
        }
        def context = ExecutionContextImpl.builder().with {
            executionListener(logger)
            workflowExecutionListener(new NoopWorkflowExecutionListener())
            frameworkProject(PROJECT_NAME)
            stepNumber(1)
            nodes(nodeSet)
            framework(framework)
            build()
        }
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        },
                        Mock(StepExecutionItem) {
                            getType() >> 'blah2'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result
        def t = new Thread({
            result = engine.executeWorkflowImpl(context, item)
            println("finished execute workflow")
        }
        )

        new Thread({
            TestCountDownLatch.await(20, TimeUnit.SECONDS)
            println "causing interrupt..."
            t.interrupt()
        }
        ).start()
        t.start()
        t.join()

        then:
        null != result
        result.stepFailures.size() == 1
        result.stepFailures.keySet() == [2] as Set
        result.stepFailures[2].failureReason == StepFailureReason.Interrupted
        result.stepFailures[2].failureMessage == 'Cancellation while running step [2]'
        !result.success

    }

    def "abort and throwing an exception on log event"() {
        given:
        def engine = new EngineWorkflowExecutor(framework)
        def builder = new MyEngineBuilder()
        engine.setWorkflowSystemBuilderSupplier({->builder})
        TestCountDownLatch = new CountDownLatch(1)

        framework.getStepExecutionService().registerClass('blah', TestAbortStepExecutor)
        framework.getWorkflowStrategyService().registerClass('test-strategy', TestWorkflowStrategy)

        def logger = new LogListenerThrowingException()
        def nodeSet = Mock(INodeSet){
            getNodes() >> Arrays.asList(new NodeEntryImpl("set1node1"))
        }

        def context = ExecutionContextImpl.builder().
                executionListener(logger).
                workflowExecutionListener(new NoopWorkflowExecutionListener()).
                frameworkProject(PROJECT_NAME).
                stepNumber(1).
                nodes(nodeSet).
                framework(framework).
                build()
        def item = Mock(WorkflowExecutionItem) {
            getWorkflow() >> Mock(IWorkflow) {
                getCommands() >> [
                        Mock(StepExecutionItem) {
                            getType() >> 'blah'
                        }
                ]
                getStrategy() >> 'test-strategy'
            }
        }


        when:
        def result
        def t = new Thread({
            result = engine.executeWorkflowImpl(context, item)
            println("finished execute workflow")
        }
        )
        new Thread({
            TestCountDownLatch.await(20, TimeUnit.SECONDS)
            println "causing interrupt..."
            t.interrupt()
        }
        ).start()
        t.start()
        t.join()

        then:
        null != result
        !result.success
        result.stepFailures
        result.stepFailures.size() == 1
    }

    def "default augmentor initial state should not include shared data in state"(){
        given:
            def sut = new EngineWorkflowExecutor.DefaultAugmentor()
            def item = Mock(WorkflowExecutionItem){
                getWorkflow()>>Mock(IWorkflow){
                    isKeepgoing()>>keepgoing
                }
            }
            def context = Mock(StepExecutionContext)
        when:
            def result=sut.getInitialState(item,context)
        then:
            result.getState().size()==2
            result.getState().get(Workflows.WORKFLOW_STATE_ID_KEY)!= null
            result.getState().get(EngineWorkflowExecutor.WORKFLOW_KEEPGOING_KEY)==keepgoing.toString()

        where:
            keepgoing<<[true,false]

    }
}
