package com.dtolabs.rundeck.core.execution.workflow

import com.dtolabs.rundeck.core.execution.ExecutionContext
import com.dtolabs.rundeck.core.execution.ExecutionListener
import org.mockito.Mockito
import spock.lang.Specification

/**
 * Tests for {@link WorkflowExecutionListener#forContext(ExecutionContext)}
 */
class WorkflowExecutionListenerForContextSpec extends Specification {

    def "the context's own workflow listener wins"() {
        given:
        def wfListener = Mock(WorkflowExecutionListener)
        def context = Mock(ExecutionContext) {
            getWorkflowExecutionListener() >> wfListener
            getExecutionListener() >> Mock(ExecutionListener)
        }

        expect:
        WorkflowExecutionListener.forContext(context).is(wfListener)
    }

    def "falls back to an execution listener that is also a workflow listener"() {
        given:
        //Mockito rather than a Spock mock: Spock 2.3 throws an NPE for a dual-interface mock
        def both = Mockito.mock(ExecutionListener, Mockito.withSettings().extraInterfaces(WorkflowExecutionListener))
        def context = Mock(ExecutionContext) {
            getWorkflowExecutionListener() >> null
            getExecutionListener() >> both
        }

        expect:
        WorkflowExecutionListener.forContext(context).is(both)
    }

    def "returns null when the context has no workflow listener"() {
        given:
        def context = Mock(ExecutionContext) {
            getWorkflowExecutionListener() >> null
            getExecutionListener() >> Mock(ExecutionListener)
        }

        expect:
        WorkflowExecutionListener.forContext(context) == null
    }
}
