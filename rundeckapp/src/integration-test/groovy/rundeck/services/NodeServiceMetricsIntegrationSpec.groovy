/*
 * Copyright 2026 PagerDuty, Inc.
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
package rundeck.services

import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.NodeSetImpl
import grails.testing.mixin.integration.Integration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import spock.lang.Specification

/**
 * Checks, in the real Spring context, that {@link NodeService} receives a MeterRegistry and that the per-project
 * node gauges reach the Prometheus scrape output served by /monitoring/prometheus.
 */
@Integration
class NodeServiceMetricsIntegrationSpec extends Specification {

    private static final String PROJECT = 'node-metrics-it'

    @Autowired
    NodeService nodeService
    @Autowired
    ApplicationContext applicationContext

    def "NodeService is wired with the application's MeterRegistry"() {
        expect:
        nodeService.meterRegistry != null
    }

    def "recorded node counts appear in the Prometheus scrape output"() {
        given: "a project that exists"
        def originalFrameworkService = nodeService.frameworkService
        nodeService.frameworkService = Stub(FrameworkService) {
            getRundeckFramework() >> Stub(com.dtolabs.rundeck.core.common.Framework) {
                getFrameworkProjectMgr() >> Stub(com.dtolabs.rundeck.core.common.ProjectManager) {
                    existsFrameworkProject(PROJECT) >> true
                }
            }
        }
        def nodes = new NodeSetImpl()
        ['a', 'b', 'c'].each { nodes.putNode(new NodeEntryImpl(it)) }

        when:
        nodeService.recordProjectNodeCount(PROJECT, nodes, 0)
        def scrape = applicationContext.getBean('prometheusMeterRegistry').scrape()

        then:
        scrape =~ /(?m)^rundeck_project_nodes\{[^}]*project="${PROJECT}"[^}]*\} 3\.0$/
        scrape =~ /(?m)^rundeck_project_nodes_source_errors\{[^}]*project="${PROJECT}"[^}]*\} 0\.0$/
        scrape =~ /(?m)^rundeck_project_nodes_last_load_timestamp_seconds\{[^}]*project="${PROJECT}"[^}]*\} /

        cleanup:
        nodeService.frameworkService = originalFrameworkService
        nodeService.meterRegistry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', PROJECT).meters()
                   .each { nodeService.meterRegistry.remove(it) }
        nodeService.meterRegistry.find(NodeService.PROJECT_NODES_SOURCE_ERRORS_GAUGE).tag('project', PROJECT).meters()
                   .each { nodeService.meterRegistry.remove(it) }
        nodeService.meterRegistry.find(NodeService.PROJECT_NODES_LAST_LOAD_GAUGE).tag('project', PROJECT).meters()
                   .each { nodeService.meterRegistry.remove(it) }
    }
}
