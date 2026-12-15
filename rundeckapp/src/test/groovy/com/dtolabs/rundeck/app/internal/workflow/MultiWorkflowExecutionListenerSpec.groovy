package com.dtolabs.rundeck.app.internal.workflow

import com.dtolabs.rundeck.core.common.INodeEntry
import com.dtolabs.rundeck.core.execution.ExecutionContext
import com.dtolabs.rundeck.core.execution.ExecutionListener
import com.dtolabs.rundeck.core.execution.StepExecutionItem
import com.dtolabs.rundeck.core.execution.workflow.WorkflowExecutionListener
import spock.lang.Specification

/**
 * Tests that {@link MultiWorkflowExecutionListener} forwards skip events. WorkflowExecutionListener
 * declares the skip methods as no-op defaults, so a missing override would silently swallow them.
 */
class MultiWorkflowExecutionListenerSpec extends Specification {

    def "skipWorkflowItem is forwarded to every listener in order"() {
        given:
        def first = Mock(WorkflowExecutionListener)
        def second = Mock(WorkflowExecutionListener)
        def item = Mock(StepExecutionItem)
        def multi = MultiWorkflowExecutionListener.create(Mock(ExecutionListener), [first, second])

        when:
        multi.skipWorkflowItem(3, item)

        then:
        1 * first.skipWorkflowItem(3, item)

        then:
        1 * second.skipWorkflowItem(3, item)
    }

    def "skipExecuteNodeStep is forwarded to every listener in order"() {
        given:
        def first = Mock(WorkflowExecutionListener)
        def second = Mock(WorkflowExecutionListener)
        def context = Mock(ExecutionContext)
        def item = Mock(StepExecutionItem)
        def node = Mock(INodeEntry)
        def multi = MultiWorkflowExecutionListener.create(Mock(ExecutionListener), [first, second])

        when:
        multi.skipExecuteNodeStep(context, item, node)

        then:
        1 * first.skipExecuteNodeStep(context, item, node)

        then:
        1 * second.skipExecuteNodeStep(context, item, node)
    }
}
