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

package rundeck.services.workflow


import com.dtolabs.rundeck.app.internal.workflow.MutableWorkflowStateImpl
import com.dtolabs.rundeck.app.internal.workflow.MutableWorkflowStateImplTest
import com.dtolabs.rundeck.app.internal.workflow.MutableWorkflowStepStateImpl
import grails.converters.JSON
import spock.lang.Specification
import spock.lang.Unroll

import static com.dtolabs.rundeck.core.execution.workflow.state.StateUtils.stepIdentifier

@Unroll
class StateMappingSpec extends Specification {

    public static final ArrayList<LinkedHashMap<String, LinkedHashMap<String, Serializable>>> STATE_CHANGES1 = [
        [
            "workflow": [
                "date" : "2014-09-05T21:28:04Z",
                "nodes": [
                    "localhost"
                ],
                "state": "RUNNING"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : [
                    "failureReason": "NonZeroResultCode"
                ],
                "state"       : "FAILED",
                "errorMessage": "Result code was 1",
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "meta"        : [
                    "handlerTriggered": "true"
                ],
                "state"       : "RUNNING_HANDLER",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "RUNNING_HANDLER",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e"
            ]
        ],
        //this state transition should apply to step "1"
        [
            "subworkflow": [
                "quell": false,
                "nodes": [
                    "alpha1",
                    "alpha2",
                    "alpha4"
                ],
                "state": "RUNNING",
                "index": 0,
                "ident": "1e@node=localhost",
                "date" : "2014-09-05T21:28:04Z"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha1",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha1",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha2",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha2",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha4",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "alpha4",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:06Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "subworkflow": [
                "quell": false,
                "nodes": null,
                "state": "SUCCEEDED",
                "index": 0,
                "ident": "1e@node=localhost",
                "date" : "2014-09-05T21:28:06Z"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:06Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost"
            ]
        ],
        [
            "workflow": [
                "date" : "2014-09-05T21:28:06Z",
                "nodes": [
                    "localhost"
                ],
                "state": "SUCCEEDED"
            ]
        ],
    ]
    public static final ArrayList<LinkedHashMap<String, LinkedHashMap<String, Serializable>>> STATE_CHANGES2 = [
        [
            "workflow": [
                "date" : "2014-09-05T21:28:04Z",
                "nodes": [
                    "localhost"
                ],
                "state": "RUNNING"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : [
                    "failureReason": "NonZeroResultCode"
                ],
                "state"       : "FAILED",
                "errorMessage": "Result code was 1",
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1"
            ]
        ],
        [
            "step": [
                "meta"        : [
                    "handlerTriggered": "true"
                ],
                "state"       : "RUNNING_HANDLER",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "RUNNING_HANDLER",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e"
            ]
        ],
        //this state transition should apply to step "1"
        [
            "subworkflow": [
                "quell": false,
                "nodes": [
                    "alpha1",
                    "alpha2",
                    "alpha4"
                ],
                "state": "RUNNING",
                "index": 0,
                "ident": "1e@node=localhost",
                "date" : "2014-09-05T21:28:04Z"
            ]
        ],
        [
            "step": [
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:04Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],

        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "RUNNING",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:05Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:06Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost/1"
            ]
        ],
        [
            "subworkflow": [
                "quell": false,
                "nodes": null,
                "state": "SUCCEEDED",
                "index": 0,
                "ident": "1e@node=localhost",
                "date" : "2014-09-05T21:28:06Z"
            ]
        ],
        [
            "step": [
                "node"        : "localhost",
                "meta"        : null,
                "state"       : "SUCCEEDED",
                "errorMessage": null,
                "date"        : "2014-09-05T21:28:06Z",
                "index"       : 0,
                "ident"       : "1e@node=localhost"
            ]
        ],
        [
            "workflow": [
                "date" : "2014-09-05T21:28:06Z",
                "nodes": [
                    "localhost"
                ],
                "state": "SUCCEEDED"
            ]
        ],
    ]

    def "stepStatesForNode from grails json parser with missing nodeState"() {
        given:
            def sut = new StateMapping()
            def json = '''{
"nodes":{
"Anode":[
    {
        "stepctx":"1/1"
    }
],
"MissingNode":[
    {
        "stepctx":"1/1"
    }
]
},
"steps":[
    {
    "parameterStates":{},
    "workflow":{
        "steps":[
            {
                "nodeStates":{
                    "Anode":{"state":"test"}
                }
            }
        ]
    }
    }
]
}'''
            def map = JSON.parse(json)
        when:
            def result = sut.stepStatesForNode(map, node)
        then:
            result == expect
        where:
            node          | expect
            'Anode'       | [[stepctx: '1/1', state: 'test']]
            'MissingNode' | [[stepctx: '1/1']]

    }


    def "expected outcome from mapof method over an execution with subworkflows"() {
        given: 'a state where step 1 runs over localhost, it fails and runs referenced job error handler over 3 nodes (alpha1, alpha2, alpha4)'
            def sut = new StateMapping()
            def mutableStep1 = new MutableWorkflowStepStateImpl(stepIdentifier(1))
            mutableStep1.nodeStep = true
            def state = new MutableWorkflowStateImpl(['localhost'], 1, [0: mutableStep1])
            MutableWorkflowStateImplTest.processStateChanges(state, STATE_CHANGES1)
        when:
            def result = sut.mapOf(1, state)
        then:
            result.executionId == expect.executionId
            mapEntriesAreEqualIgnoringDates(result, expect)
        where:
            expect = [
                executionId   : 1,
                nodes         : [
                    localhost: [[stepctx: "1", executionState: 'SUCCEEDED']]
                ],
                serverNode    : null,
                executionState: 'SUCCEEDED',
                completed     : true,
                targetNodes   : ['localhost'],
                allNodes: ['localhost','alpha1', 'alpha2', 'alpha4'],
                stepCount     : 1,
                updateTime    : '2014-09-06T00:28:06Z',
                startTime     : '2014-09-06T00:28:04Z',
                endTime       : '2014-09-06T00:28:06Z',
                steps         : [
                    [
                        hasSubworkflow : true,
                        workflow       : [
                            executionState: 'SUCCEEDED',
                            completed     : true,
                            targetNodes   : ['alpha1', 'alpha2', 'alpha4'],
                            allNodes      : [],
                            stepCount     : 1, updateTime: '2014-09-06T00:28:06Z', startTime: '2014-09-06T00:28:04Z',
                            endTime       : '2014-09-06T00:28:06Z',
                            steps         : [
                                [
                                    nodeStates     :
                                        [
                                            alpha2: [executionState: 'SUCCEEDED', startTime: '2014-09-06T00:28:05Z',
                                                     updateTime    : '2014-09-06T00:28:05Z', duration: 0L, endTime:
                                                         '2014-09-06T00:28:05Z'],
                                            alpha4: [executionState: 'SUCCEEDED', startTime: '2014-09-06T00:28:05Z',
                                                     updateTime    : '1234-1234-1234T2134:28:06Z', duration: 1000L, endTime:
                                                         '2014-09-06T00:28:06Z'],
                                            alpha1: [executionState: 'SUCCEEDED', startTime: '2014-09-06T00:28:04Z',
                                                     updateTime    : '2014-09-06T00:28:05Z', duration: 1000L, endTime:
                                                         '2014-09-06T00:28:05Z']
                                        ],
                                    parameterStates: [:],
                                    id             : '1',
                                    stepctx        : '1/1',
                                    nodeStep       : true,
                                    executionState : 'SUCCEEDED',
                                    startTime      : '2014-09-06T00:28:04Z',
                                    updateTime     : '2014-09-06T00:28:05Z',
                                    duration       : 2000L,
                                    endTime        : '2014-09-06T00:28:06Z'
                                ]
                            ]
                        ],
                        nodeStates     : [
                            localhost: [
                                executionState: 'SUCCEEDED',
                                startTime     : '2014-09-06T00:28:04Z',
                                updateTime    : '2014-09-06T00:28:06Z',
                                duration      : 2000L,
                                endTime       : '2014-09-06T00:28:06Z'
                            ]
                        ],
                        parameterStates: [:],
                        id             : '1',
                        stepctx        : '1',
                        nodeStep       : true,
                        executionState : 'SUCCEEDED',
                        startTime      : '2014-09-06T00:28:04Z',
                        updateTime     : '2014-09-06T00:28:04Z',
                        duration       : 2000L,
                        endTime        : '2014-09-06T00:28:06Z'
                    ]
                ]
            ]
    }

    def "summarizeForNode should ignore never-run conditional branch steps when computing duration"() {
        given: 'one executed branch step and one NOT_STARTED branch with finalization endTime'
            def sut = new StateMapping()
            def workflowMap = [
                startTime: '2014-09-05T21:28:04Z',
                endTime  : '2014-09-05T21:28:06Z',
            ]
            def steps = [
                [
                    stepctx        : '1/1/1',
                    executionState : 'SUCCEEDED',
                    startTime      : '2014-09-05T21:28:04Z',
                    endTime        : '2014-09-05T21:28:05Z',
                    duration       : 1000L,
                ],
                [
                    stepctx        : '1/1/2',
                    executionState : 'NOT_STARTED',
                    updateTime     : '2014-09-05T21:28:43Z',
                    endTime        : '2014-09-05T21:28:43Z',
                ],
            ]
        when:
            def summary = sut.summarizeForNode(workflowMap, 'localhost', steps)
        then:
            summary.duration == 1000L
    }

    def "summarizeForNode should ignore parameterized step entries when computing duration"() {
        given: 'a step and its per-parameter breakdown entry with a much later endTime'
            def sut = new StateMapping()
            def steps = [
                [
                    stepctx        : '1',
                    executionState : 'SUCCEEDED',
                    startTime      : '2014-09-05T21:28:04Z',
                    endTime        : '2014-09-05T21:28:05Z',
                    duration       : 1000L,
                ],
                [
                    stepctx        : '1@node=localhost',
                    executionState : 'SUCCEEDED',
                    startTime      : '2014-09-05T21:28:04Z',
                    endTime        : '2014-09-05T21:28:20Z',
                    duration       : 16000L,
                ],
            ]
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then:
            summary.duration == 1000L
    }

    def "summarizeForNode should not clamp duration to a negative value when execution endTime precedes startTime"() {
        given: 'malformed workflow map where endTime is before startTime'
            def sut = new StateMapping()
            def workflowMap = [
                startTime: '2014-09-05T21:28:10Z',
                endTime  : '2014-09-05T21:28:04Z',
            ]
            def steps = [
                [
                    stepctx        : '1',
                    executionState : 'SUCCEEDED',
                    startTime      : '2014-09-05T21:28:04Z',
                    endTime        : '2014-09-05T21:28:05Z',
                    duration       : 1000L,
                ],
            ]
        when:
            def summary = sut.summarizeForNode(workflowMap, 'localhost', steps)
        then:
            summary.duration == 1000L
    }

    def "summarize node should include step parent steps only"() {
        given: 'node step has subworkflow error handler'
            def sut = new StateMapping()
            def mutableStep1 = new MutableWorkflowStepStateImpl(stepIdentifier(1))
            mutableStep1.nodeStep = true
            def state = new MutableWorkflowStateImpl(['localhost'], 1, [0: mutableStep1])
            MutableWorkflowStateImplTest.processStateChanges(state, STATE_CHANGES2)
        when: "summarize node state"
            def result = sut.mapOf(1, state)
            def summarized = sut.summarize(result, ['localhost'], true)
        then: "node has states for step 1 only"
            summarized.nodeSteps['localhost'].size() == 2
            summarized.nodeSteps['localhost'].find { it.stepctx == '1/1' } != null
            summarized.nodeSteps['localhost'].find { it.stepctx == '1' } != null
    }

    def "summarizeForNode should set node summary startTime to the earliest step start time"() {
        given: 'node step has subworkflow error handler, with a parent step and a later-starting sub-step'
            def sut = new StateMapping()
            def mutableStep1 = new MutableWorkflowStepStateImpl(stepIdentifier(1))
            mutableStep1.nodeStep = true
            def state = new MutableWorkflowStateImpl(['localhost'], 1, [0: mutableStep1])
            MutableWorkflowStateImplTest.processStateChanges(state, STATE_CHANGES2)
        when: "summarize node state"
            def result = sut.mapOf(1, state)
            def summarized = sut.summarize(result, ['localhost'], true)
        then: "node summary startTime matches the earliest of its steps' own startTime values, not a later one"
            def stepStartTimes = summarized.nodeSteps['localhost']*.startTime
            stepStartTimes.size() == 2
            summarized.nodeSummaries['localhost'].startTime == stepStartTimes.min()
            summarized.nodeSummaries['localhost'].startTime != stepStartTimes.max()
    }

    @spock.lang.Unroll
    def "summarizeForNode treats SKIPPED steps as neutral: #states -> #expectedState"() {
        given:
            def sut = new StateMapping()
            def steps = states.withIndex().collect { st, i ->
                [stepctx: "${i + 1}".toString(), executionState: st]
            }
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then:
            summary.summaryState == expectedState
            (summary.SKIPPED ?: 0) == expectedSkipped
        where:
            states                                    | expectedState         | expectedSkipped
            ['SUCCEEDED', 'SKIPPED', 'SUCCEEDED']     | 'SUCCEEDED'           | 1
            ['SUCCEEDED', 'SKIPPED']                  | 'SUCCEEDED'           | 1
            ['SKIPPED', 'SKIPPED']                    | 'SUCCEEDED'           | 2
            ['SUCCEEDED', 'SUCCEEDED']                | 'SUCCEEDED'           | 0
            ['SUCCEEDED', 'SKIPPED', 'FAILED']        | 'FAILED'              | 0
            ['SUCCEEDED', 'SKIPPED', 'NOT_STARTED']   | 'PARTIAL_NOT_STARTED' | 0
            ['SUCCEEDED', 'NOT_STARTED', 'NOT_STARTED'] | 'PARTIAL_NOT_STARTED' | 0
            ['NOT_STARTED', 'NOT_STARTED']            | 'NOT_STARTED'         | 0
    }

    def "summarizeForNode does not count SKIPPED steps as did-not-succeed in PARTIAL_SUCCEEDED"() {
        given:
            def sut = new StateMapping()
            def steps = [
                [stepctx: '1', executionState: 'SUCCEEDED'],
                [stepctx: '2', executionState: 'SKIPPED'],
                [stepctx: '3', executionState: 'ABORTED'],
            ]
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then: "only the aborted step did not succeed"
            summary.summaryState == 'PARTIAL_SUCCEEDED'
            summary.PARTIAL_SUCCEEDED == 1
    }

    def "summarizeForNode ignores SKIPPED steps when computing duration"() {
        given:
            def sut = new StateMapping()
            def steps = [
                [
                    stepctx       : '1',
                    executionState: 'SUCCEEDED',
                    startTime     : '2014-09-05T21:28:04Z',
                    endTime       : '2014-09-05T21:28:05Z',
                ],
                [
                    stepctx       : '2',
                    executionState: 'SKIPPED',
                    startTime     : '2014-09-05T21:28:43Z',
                    updateTime    : '2014-09-05T21:28:43Z',
                    endTime       : '2014-09-05T21:28:43Z',
                ],
            ]
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then:
            summary.duration == 1000L
    }

    def "stateCompare ranks SKIPPED lowest so a succeeded step is the current step"() {
        given:
            def sut = new StateMapping()
        expect:
            sut.stateCompare('SKIPPED', 'SUCCEEDED')
            !sut.stateCompare('SUCCEEDED', 'SKIPPED')
            sut.stateCompare('SKIPPED', 'FAILED')
    }

    def "execution state data persisted before SKIPPED existed still maps"() {
        given:
            def sut = new StateMapping()
            def steps = [
                [stepctx: '1', executionState: 'SUCCEEDED'],
                [stepctx: '2', executionState: 'NOT_STARTED'],
            ]
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then: "unchanged: a never-started step still leaves the node incomplete"
            summary.summaryState == 'PARTIAL_NOT_STARTED'
            summary.PARTIAL_NOT_STARTED == 1
    }

    /**
     * The summary of a NOT_STARTED or PARTIAL_NOT_STARTED node no longer carries total, SUCCEEDED and
     * NOT_STARTED. The client used them to infer skipped steps; a real SKIPPED state replaces that, so they
     * were removed on purpose and this guards against them coming back by accident.
     */
    @spock.lang.Unroll
    def "summarizeForNode no longer exposes total, SUCCEEDED and NOT_STARTED on a #expectedState node"() {
        given:
            def sut = new StateMapping()
            def steps = states.withIndex().collect { st, i ->
                [stepctx: "${i + 1}".toString(), executionState: st]
            }
        when:
            def summary = sut.summarizeForNode([:], 'localhost', steps)
        then:
            summary.summaryState == expectedState
            !summary.containsKey('total')
            !summary.containsKey('SUCCEEDED')
            !summary.containsKey('NOT_STARTED')
        where:
            states                                      | expectedState
            ['NOT_STARTED', 'NOT_STARTED']              | 'NOT_STARTED'
            ['SUCCEEDED', 'NOT_STARTED', 'NOT_STARTED'] | 'PARTIAL_NOT_STARTED'
    }

    boolean mapEntriesAreEqualIgnoringDates(given, expected) {
        //assume they are the same type
        if (given instanceof Map) {
            for (def k : given.keySet()) {
                return mapEntriesAreEqualIgnoringDates(given[k], expected[k])
            }
        }
        if (given instanceof List) {
            given.eachWithIndex { val, ix ->
                return mapEntriesAreEqualIgnoringDates(val, expected[ix])
            }
        }
        if (given instanceof Date)
            return true

        return given == expected
    }
}
