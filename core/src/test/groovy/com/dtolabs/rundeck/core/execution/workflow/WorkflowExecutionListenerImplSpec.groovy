package com.dtolabs.rundeck.core.execution.workflow

import com.dtolabs.rundeck.core.Constants
import com.dtolabs.rundeck.core.common.INodeEntry
import com.dtolabs.rundeck.core.execution.ExecutionContext
import com.dtolabs.rundeck.core.execution.ExecutionLogger
import com.dtolabs.rundeck.core.execution.StepExecutionItem
import spock.lang.Specification

/**
 * Tests that skip events on an override listener reach the root {@link WorkflowExecutionListenerImpl}.
 * A missing delegate forward would leave the override logging to its own logger instead.
 */
class WorkflowExecutionListenerImplSpec extends Specification {

    def "skipWorkflowItem on an override is handled by the root listener"() {
        given:
        def rootLogger = Mock(ExecutionLogger)
        def overrideLogger = Mock(ExecutionLogger)
        def root = new WorkflowExecutionListenerImpl(null, rootLogger)
        def override = new WorkflowExecutionListenerImpl(root, overrideLogger)
        def item = Mock(StepExecutionItem) { getType() >> 'script' }

        when:
        override.skipWorkflowItem(2, item)

        then:
        1 * rootLogger.log(Constants.DEBUG_LEVEL, { it.contains('Skip step: 2,script') })
        0 * overrideLogger._
    }

    def "skipExecuteNodeStep on an override is handled by the root listener"() {
        given:
        def rootLogger = Mock(ExecutionLogger)
        def overrideLogger = Mock(ExecutionLogger)
        def root = new WorkflowExecutionListenerImpl(null, rootLogger)
        def override = new WorkflowExecutionListenerImpl(root, overrideLogger)
        def item = Mock(StepExecutionItem) { getType() >> 'exec' }
        def node = Mock(INodeEntry) { getNodename() >> 'node1' }

        when:
        override.skipExecuteNodeStep(Mock(ExecutionContext), item, node)

        then:
        1 * rootLogger.log(Constants.DEBUG_LEVEL, { it.contains('skipExecuteNodeStep(node1): exec') })
        0 * overrideLogger._
    }
}
