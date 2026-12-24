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

package rundeck.services

import com.dtolabs.rundeck.core.common.Framework
import com.dtolabs.rundeck.core.common.INodeSet
import com.dtolabs.rundeck.core.common.ProjectNodeSupport
import com.dtolabs.rundeck.core.common.IRundeckProjectConfig
import com.dtolabs.rundeck.core.common.NodeEntryImpl
import com.dtolabs.rundeck.core.common.NodeSetImpl
import com.dtolabs.rundeck.core.common.ProjectManager
import com.dtolabs.rundeck.core.plugins.Closeables
import com.dtolabs.rundeck.core.plugins.ConfiguredPlugin
import com.dtolabs.rundeck.core.plugins.PluginRegistry
import com.dtolabs.rundeck.core.resources.FileResourceModelSource
import com.dtolabs.rundeck.core.resources.ResourceModelSource
import com.dtolabs.rundeck.core.resources.ResourceModelSourceFactory
import com.dtolabs.rundeck.core.resources.ResourceModelSourceService
import com.dtolabs.rundeck.core.resources.format.ResourceFormatGenerator
import com.dtolabs.rundeck.core.resources.format.ResourceFormatGeneratorService
import grails.testing.services.ServiceUnitTest
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.rundeck.app.spi.Services
import org.springframework.core.task.AsyncTaskExecutor
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.WriterAppender
import org.apache.logging.log4j.core.config.LoggerConfig
import org.apache.logging.log4j.core.layout.PatternLayout
import rundeck.services.nodes.CachedProjectNodes
import spock.lang.Specification
import spock.lang.Unroll

/**
 * Created by greg on 2/3/16.
 */
class NodeServiceSpec extends Specification implements ServiceUnitTest<NodeService> {
    private static final String RESOURCE_TMP_DIR = '/tmp/rundeckNodeServiceSpec'

    def setup(){

        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
        }
    }
    def "get nodes project DNE"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        when:
        def result = service.getNodes('test1')


        then:
        1 * service.frameworkService.getRundeckFramework() >> Mock(Framework) {
            1 * getFrameworkProjectMgr() >> Mock(ProjectManager) {
                1 * existsFrameworkProject('test1') >> false
            }
        }
        IllegalArgumentException e = thrown()
        e.message == 'Project does not exist: test1'
    }

    def "get nodes project exists"() {
        given:
        service.frameworkService = Mock(FrameworkService)
        INodeSet nodeSet = new NodeSetImpl()
        nodeSet.putNode(new NodeEntryImpl('anode'))
        def properties = [

                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'resources.source.1.config.includeServerNode'        : 'true',
                          'project.nodeCache.enabled':'false'
        ]

        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date()
        )
        def modelSourceFactory = Mock(ResourceModelSourceFactory)
        def modelSource = Mock(ResourceModelSource)

        def frameWorkService = Mock(FrameworkService)
        def pluginService = Mock(PluginService)
        def nodeSourceLoaderService =  new NodeSourceLoaderService()
        def projectManagerService = Mock(ProjectManagerService)

        nodeSourceLoaderService.pluginService = pluginService
        nodeSourceLoaderService.frameworkService = frameWorkService
        nodeSourceLoaderService.projectManagerService = projectManagerService
        nodeSourceLoaderService.rundeckSpiBaseServicesProvider = Mock(Services)

        service.nodeSourceLoaderService = nodeSourceLoaderService
        service.frameworkService = frameWorkService

        when:
        def result = service.getNodes('test1')
        def nodes1 = result.getNodeSet()


        then:
        frameWorkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                0 * getCloseableSourceForConfiguration('file', _) >> Closeables.closeableProvider(modelSource)
            }
        }
        1 * projectManagerService.getNonAuthorizingProjectServicesForPlugin('test1','ResourceModelSource','file')
        1 * pluginService.getRundeckPluginRegistry()>>Mock(PluginRegistry){
            1 * retainConfigurePluginByName('file', _, _, _) >>
            new ConfiguredPlugin(modelSourceFactory, [:], Closeables.closeableProvider(modelSourceFactory, null))
        }
        0 * pluginService.retainPlugin('file', _) >> Closeables.closeableProvider(modelSourceFactory)
        1 * modelSourceFactory.createResourceModelSource(_,_) >> modelSource
        _ * modelSource.getNodes() >> nodeSet
        null != nodes1.getNode('anode')
        nodes1.nodeNames as List == ['anode']
    }

    def "recordProjectNodeCount sets node count and last load gauges tagged by project"() {
        given:
        def registry = metricsOn(['proj1'])
        INodeSet nodeSet = new NodeSetImpl()
        nodeSet.putNode(new NodeEntryImpl('a'))
        nodeSet.putNode(new NodeEntryImpl('b'))

        when:
        service.recordProjectNodeCount('proj1', nodeSet)

        then:
        registry.get(NodeService.PROJECT_NODES_GAUGE).tag('project', 'proj1').gauge().value() == 2d
        registry.get(NodeService.PROJECT_NODES_LAST_LOAD_GAUGE).tag('project', 'proj1').gauge().value() > 0d

        when: 'a later load finds fewer nodes'
        nodeSet.nodes.remove(nodeSet.getNode('b'))
        service.recordProjectNodeCount('proj1', nodeSet)

        then: 'the same gauge is updated, not duplicated'
        registry.find(NodeService.PROJECT_NODES_GAUGE).gauges().size() == 1
        registry.get(NodeService.PROJECT_NODES_GAUGE).tag('project', 'proj1').gauge().value() == 1d
    }

    def "recordProjectNodeCount is a no-op when disabled or without a registry"() {
        given:
        def registry = metricsOn([], { false })

        when:
        service.recordProjectNodeCount('proj1', new NodeSetImpl())
        service.meterRegistry = null
        service.recordProjectNodeCount('proj1', new NodeSetImpl())

        then:
        registry.getMeters().isEmpty()
    }

    def "refreshProjectNodes removes gauges only when the project no longer exists"() {
        given:
        def existing = ['keep', 'gone'] as Set
        def registry = metricsOn(existing)
        service.recordProjectNodeCount('keep', new NodeSetImpl())
        service.recordProjectNodeCount('gone', new NodeSetImpl())
        existing.remove('gone')

        when:
        service.refreshProjectNodes('keep')
        service.refreshProjectNodes('gone')

        then:
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'keep').gauge() != null
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'gone').gauge() == null
        registry.find(NodeService.PROJECT_NODES_LAST_LOAD_GAUGE).tag('project', 'gone').gauge() == null
    }

    def "refreshProjectNodes looks an existing project up once and keeps its gauges"() {
        given:
        def registry = metricsOn()
        int lookups = 0
        service.frameworkService = Stub(FrameworkService) {
            getRundeckFramework() >> Stub(Framework) {
                getFrameworkProjectMgr() >> Stub(ProjectManager) {
                    existsFrameworkProject('p1') >> { lookups++; true }
                }
            }
        }
        service.recordProjectNodeCount('p1', new NodeSetImpl())
        lookups = 0

        when:
        service.refreshProjectNodes('p1')

        then: 'one lookup, outside the map lock, and no second one under it'
        lookups == 1
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'p1').gauge() != null
    }

    def "cleanup after a delete also removes gauges from a first registration that is still in progress"() {
        given: "a registration that read the project as existing but has not published its gauges yet"
        def registry = metricsOn()
        def inLookup = new java.util.concurrent.CountDownLatch(1)
        def deleteSeen = new java.util.concurrent.CountDownLatch(1)
        //not a Spock mock: a mock serializes calls, so the blocked lookup would also block the cleanup thread
        def projects = [existsFrameworkProject: { String name ->
            if (Thread.currentThread().name == 'registering') {
                inLookup.countDown()
                deleteSeen.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return true
            }
            deleteSeen.countDown()
            false
        }] as ProjectManager
        service.frameworkService = Stub(FrameworkService) {
            getRundeckFramework() >> Stub(Framework) { getFrameworkProjectMgr() >> projects }
        }
        def registering = Thread.start('registering') { service.recordProjectNodeCount('p1', new NodeSetImpl()) }
        assert inLookup.await(5, java.util.concurrent.TimeUnit.SECONDS)

        when: "the delete commits and its cleanup runs while the registration is in progress"
        service.refreshProjectNodes('p1')
        registering.join(10000)

        then:
        registry.getMeters().isEmpty()

        cleanup:
        deleteSeen?.countDown()
        registering?.join(10000)
    }

    def "refreshProjectNodes does not throw when the project lookup fails"() {
        given:
        def fail = false
        def registry = metricsOn()
        service.frameworkService = Stub(FrameworkService) {
            getRundeckFramework() >> Stub(Framework) {
                getFrameworkProjectMgr() >> Stub(ProjectManager) {
                    existsFrameworkProject('p1') >> { if (fail) { throw new IllegalStateException('lookup down') }; true }
                }
            }
        }
        service.recordProjectNodeCount('p1', new NodeSetImpl())
        fail = true

        when:
        service.refreshProjectNodes('p1')

        then:
        noExceptionThrown()
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'p1').gauge() != null
    }

    def "inside a transaction refreshProjectNodes removes gauges only after the commit"() {
        given:
        def existing = ['gone'] as Set
        def registry = metricsOn(existing)
        service.recordProjectNodeCount('gone', new NodeSetImpl())
        existing.remove('gone')
        TransactionSynchronizationManager.initSynchronization()

        when: "refreshed inside the deleting transaction"
        service.refreshProjectNodes('gone')
        def beforeCommit = registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'gone').gauge()
        TransactionSynchronizationManager.synchronizations.each { it.afterCommit() }

        then: "a load that still sees the project can register until the commit, and the commit removes it"
        beforeCommit != null
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'gone').gauge() == null

        cleanup:
        TransactionSynchronizationManager.clearSynchronization()
    }

    def "disabling the metrics at runtime removes the registered gauges"() {
        given:
        def enabled = true
        def registry = metricsOn(['p1', 'p2'], { enabled })
        service.recordProjectNodeCount('p1', new NodeSetImpl())
        service.recordProjectNodeCount('p2', new NodeSetImpl())

        when:
        enabled = false
        service.recordProjectNodeCount('p1', new NodeSetImpl())

        then:
        registry.getMeters().isEmpty()

        when: 're-enabled'
        enabled = true
        service.recordProjectNodeCount('p1', new NodeSetImpl())

        then:
        registry.find(NodeService.PROJECT_NODES_GAUGE).tag('project', 'p1').gauge() != null
    }

    def "later loads of a registered project take no project lookup and still update the gauges"() {
        given:
        def registry = new SimpleMeterRegistry()
        service.meterRegistry = registry
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >> true
        }
        int lookups = 0
        def projectMgr = Stub(com.dtolabs.rundeck.core.common.ProjectManager) {
            existsFrameworkProject('p1') >> { lookups++; true }
        }
        service.frameworkService = Stub(FrameworkService) {
            getRundeckFramework() >> Stub(com.dtolabs.rundeck.core.common.Framework) {
                getFrameworkProjectMgr() >> projectMgr
            }
        }
        INodeSet two = new NodeSetImpl()
        two.putNode(new NodeEntryImpl('a'))
        two.putNode(new NodeEntryImpl('b'))

        when:
        service.recordProjectNodeCount('p1', new NodeSetImpl())
        service.recordProjectNodeCount('p1', two)
        service.recordProjectNodeCount('p1', two)

        then: "only the registering load looked the project up"
        lookups == 1
        registry.get(NodeService.PROJECT_NODES_GAUGE).tag('project', 'p1').gauge().value() == 2d
    }

    def "a load that finishes after project deletion does not re-create the gauges"() {
        given:
        def registry = metricsOn([])

        when:
        service.recordProjectNodeCount('deleted', new NodeSetImpl())

        then:
        registry.getMeters().isEmpty()
    }

    def "partial load updates the count and still advances the last load timestamp"() {
        given:
        def registry = metricsOn(['proj1'])
        INodeSet two = new NodeSetImpl()
        two.putNode(new NodeEntryImpl('a'))
        two.putNode(new NodeEntryImpl('b'))
        INodeSet one = new NodeSetImpl()
        one.putNode(new NodeEntryImpl('a'))
        def value = { String name -> registry.get(name).tag('project', 'proj1').gauge().value() }

        when: 'a full load, then a load that returns a partial set'
        service.onProjectNodesLoaded('proj1', two)
        service.onProjectNodesLoaded('proj1', one)

        then:
        value(NodeService.PROJECT_NODES_GAUGE) == 1d
        value(NodeService.PROJECT_NODES_LAST_LOAD_GAUGE) > 0d
    }

    def "uncached getNodeSet reloads record the gauges via the onLoad callback"() {
        given:
        INodeSet loaded = new NodeSetImpl()
        loaded.putNode(new NodeEntryImpl('a'))
        INodeSet seen = null
        def cached = new CachedProjectNodes(
                doCache: false,
                source: Mock(ResourceModelSource) { getNodes() >> loaded },
                onLoad: { INodeSet n -> seen = n }
        )

        when:
        def result = cached.getNodeSet()

        then:
        result.is(loaded)
        seen.is(loaded)
    }

    def "a load that read the metrics as enabled does not register after they are disabled"() {
        given:
        def registry = new SimpleMeterRegistry()
        service.meterRegistry = registry
        //first read: enabled. Second read, inside the registration: disabled meanwhile.
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >>> [true, false]
        }
        service.frameworkService = projectsExist(['p1'])

        when:
        service.recordProjectNodeCount('p1', new NodeSetImpl())

        then:
        registry.getMeters().isEmpty()
    }

    def "a registration that finishes after the metrics were disabled removes its gauges"() {
        given:
        def registry = new SimpleMeterRegistry()
        service.meterRegistry = registry
        //reads: enabled before the lookup, enabled inside the registration, disabled once it is published
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >>> [true, true, false]
        }
        service.frameworkService = projectsExist(['p1'])

        when:
        service.recordProjectNodeCount('p1', new NodeSetImpl())

        then:
        registry.getMeters().isEmpty()
    }

    def "overlapping uncached reloads each return and report their own result"() {
        given: "the first reload blocks in its callback while a second reload completes"
        INodeSet first = new NodeSetImpl()
        first.putNode(new NodeEntryImpl('first'))
        INodeSet second = new NodeSetImpl()
        second.putNode(new NodeEntryImpl('second'))
        def calls = new java.util.concurrent.atomic.AtomicInteger(0)
        def inCallback = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        def reported = Collections.synchronizedList([])
        def cached = new CachedProjectNodes(
                doCache: false,
                source: Mock(ResourceModelSource) { getNodes() >> { calls.getAndIncrement() == 0 ? first : second } },
                onLoad: { INodeSet n ->
                    reported << n
                    if (n.is(first)) {
                        inCallback.countDown()
                        release.await()
                    }
                }
        )
        INodeSet firstResult = null
        def t1 = Thread.start { firstResult = cached.getNodeSet() }
        assert inCallback.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the second reload runs to completion before the first returns"
        def secondResult = cached.getNodeSet()
        release.countDown()
        t1.join(30000)

        then:
        !t1.alive
        secondResult.is(second)
        firstResult.is(first)
        reported.size() == 2

        cleanup: "also when the second reload throws, so the first thread is not left blocked"
        release?.countDown()
        t1?.join(30000)
    }

    def "onProjectNodesLoaded never throws"() {
        given:
        service.meterRegistry = new SimpleMeterRegistry()
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >> { throw new RuntimeException('cfg') }
        }

        when:
        service.onProjectNodesLoaded('p', new NodeSetImpl())

        then:
        noExceptionThrown()
    }

    def "node metrics are exposed as a system config prop"() {
        expect:
        service.systemConfigProps*.key == [NodeService.PROJECT_NODES_METRICS_CONFIG_KEY]
    }

    /**
     * Wires a fresh registry, the metrics enabled flag and the existing projects into the service.
     * @param existing project names that exist; read on every lookup, so a test may change it later
     * @param enabled the value of the enabled flag; read on every lookup, so a test may change it later
     * @return the registry that the service writes to
     */
    private SimpleMeterRegistry metricsOn(Collection<String> existing = [], Closure<Boolean> enabled = { true }) {
        def registry = new SimpleMeterRegistry()
        service.meterRegistry = registry
        service.configurationService = Mock(ConfigurationService) {
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >> { enabled() }
        }
        service.frameworkService = projectsExist(existing)
        registry
    }

    private FrameworkService projectsExist(Collection<String> names) {
        Mock(FrameworkService) {
            getRundeckFramework() >> Mock(Framework) {
                getFrameworkProjectMgr() >> Mock(ProjectManager) {
                    existsFrameworkProject(_) >> { args -> names.contains(args[0]) }
                }
            }
        }
    }

    def "project load threads config is exposed as a project property"() {
        expect:
        service.propertiesMapping['loadThreads'] == 'project.resources.loadThreads'
        service.projectConfigProperties.find { it.name == 'loadThreads' }.defaultValue == '1'
    }

    class PropsConfig implements IRundeckProjectConfig {
        Map<String, String> properties
        Map<String, String> projectProperties
        String name
        Date configLastModifiedTime


        @Override
        boolean hasProperty(final String key) {
            projectProperties.containsKey(key)
        }

        @Override
        Date getConfigCreatedTime() {
            return null
        }

        @Override
        String getProperty(final String property) {
            projectProperties.get(property)
        }
    }

    @Unroll
    def "get nodes when project cache #isenabled"(String isenabled, int expectedCount) {
        given:
        INodeSet nodeSet = new NodeSetImpl()
        nodeSet.putNode(new NodeEntryImpl('anode'))
        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'resources.source.1.config.includeServerNode'        : 'true',

        ]
        if (null != isenabled) {
            properties['project.nodeCache.enabled'] = isenabled
        }
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date()
        )
        def modelSource = Mock(ResourceModelSource)
        def cacheModelsource = Mock(ResourceModelSource)

        def frameWorkService = Mock(FrameworkService)
        def pluginService = Mock(PluginService)
        def nodeSourceLoaderService =  new NodeSourceLoaderService()
        def projectManagerService = Mock(ProjectManagerService)

        nodeSourceLoaderService.pluginService = pluginService
        nodeSourceLoaderService.frameworkService = frameWorkService
        nodeSourceLoaderService.projectManagerService = projectManagerService
        nodeSourceLoaderService.rundeckSpiBaseServicesProvider = Mock(Services)

        service.nodeSourceLoaderService = nodeSourceLoaderService
        service.frameworkService = frameWorkService

        frameWorkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                2 * loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                _ * getCloseableSourceForConfiguration('file', {args->
                    args['file']!='/tmp/test.xml'
                }) >> Closeables.closeableProvider(cacheModelsource)
            }
            getResourceFormatGeneratorService()>>Mock(ResourceFormatGeneratorService){
                _ * getGeneratorForFormat('resourcexml')>>Mock(ResourceFormatGenerator){

                }
            }
        }
        def modelSourceFactory = Mock(ResourceModelSourceFactory)
        0 * pluginService.retainPlugin('file', _) >> Closeables.closeableProvider(modelSourceFactory)
        1 * pluginService.getRundeckPluginRegistry()>>Mock(PluginRegistry){
            1 * retainConfigurePluginByName('file', _, _, _) >>
            new ConfiguredPlugin(modelSourceFactory, [:], Closeables.closeableProvider(modelSourceFactory, null))
        }
        1 * modelSourceFactory.createResourceModelSource(_,{args->
            args['file']=='/tmp/test.xml'
        }) >> modelSource

        when:
        def result1 = null
        def nodes1 = null
        def result2 = null
        def nodes2 = null
        def logLines = captureProjectNodeSupportLogs {
            result1 = service.getNodes('test1')
            nodes1 = result1.getNodeSet()
            result2 = service.getNodes('test1')
            nodes2 = result2.getNodeSet()
        }

        then:
        null != nodes1.getNode('anode')
        null != nodes2.getNode('anode')
        nodes1.nodeNames as List == ['anode']
        nodes2.nodeNames as List == ['anode']
        result1.doCache == ('false' != isenabled)
        expectedCount * modelSource.getNodes() >> nodeSet

        and: "source load lines are only logged when the source is queried, not on cache hits"
        logLines.count { it == 'Loading nodes from project=test1 source #1 (file)' } == expectedCount
        logLines.count { it.startsWith('Loaded 1 nodes from project=test1 source #1 (file) in ') } == expectedCount

        where:
        isenabled | expectedCount
        'true'    | 1
        'false'   | 3
        null      | 1
    }

    @Unroll
    def "get nodes when project cache with preload #defFirstLoadAsynch ignores config asynch"() {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.frameworkService = Mock(FrameworkService)
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> defFirstLoadAsynch
            0 * _(*_)
        }
        INodeSet preloadedNodes = new NodeSetImpl()
        preloadedNodes.putNode(new NodeEntryImpl('bnode'))

        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'resources.source.1.config.includeServerNode'        : 'true',

        ]
        properties['project.nodeCache.enabled'] = 'true'
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date()
        )
        def modelSource = Mock(ResourceModelSource)
        def cacheModelsource = Mock(ResourceModelSource)

        service.frameworkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                1 * loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                _ * getSourceForConfiguration('file', {args->
                    args['file']=='/tmp/test.xml' &&
                    !FileResourceModelSource.hasCacheXmlEntityLimits(args)
                }) >> modelSource
                _ * getSourceForConfiguration('file', {args->
                    args['file']!='/tmp/test.xml' &&
                    FileResourceModelSource.hasCacheXmlEntityLimits(args)
                }) >> cacheModelsource
            }
            getResourceFormatGeneratorService()>>Mock(ResourceFormatGeneratorService){
                _ * getGeneratorForFormat('resourcexml')>>Mock(ResourceFormatGenerator){

                }
            }
        }
        when:
        def result1 = service.getNodes('test1')
        def nodes1 = result1.getNodeSet()
        def result2 = service.getNodes('test1')
        def nodes2 = result2.getNodeSet()

        then:
        null != nodes1.getNode('bnode')
        null != nodes2.getNode('bnode')
        nodes1.nodeNames as List == ['bnode']
        nodes2.nodeNames as List == ['bnode']
        result1.doCache == true
        1 * service.nodeTaskExecutor.execute(_) >> {args->
            //no op. do not call closure, simulates delay in loading nodes
        }
        0 * modelSource.getNodes()
        1 * cacheModelsource.getNodes() >> preloadedNodes

        where:
        defFirstLoadAsynch | _
        true | _
        false | _

    }

    @Unroll
    def "get nodes with first load asynch defAsynch project value projAsynch"() {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.frameworkService = Mock(FrameworkService)
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> defAsynch
            0 * _(*_)
        }
        INodeSet preloadedNodes = new NodeSetImpl()
        INodeSet sourceNodes = new NodeSetImpl()
        sourceNodes.putNode(new NodeEntryImpl("bnode"))

        def properties = [
            'framework.var.dir'                                  : RESOURCE_TMP_DIR,
            'resources.source.1.type'                            : 'file',
            'resources.source.1.config.file'                     : '/tmp/test.xml',
            'resources.source.1.config.generateFileAutomatically': 'false',
            'resources.source.1.config.includeServerNode'        : 'true',

        ]
        properties['project.nodeCache.enabled'] = 'true'
        if (null != projSynch) {
            properties['project.nodeCache.firstLoadSynch'] = projSynch.toString()
        }
        def projConfig = new PropsConfig(
            projectProperties: properties,
            properties: properties,
            name: 'test1',
            configLastModifiedTime: new Date()
        )
        def modelSource = Mock(ResourceModelSource)
        def cacheModelsource = Mock(ResourceModelSource)
        def modelSourceFactory = Mock(ResourceModelSourceFactory)

        def frameWorkService = Mock(FrameworkService)
        def pluginService = Mock(PluginService)
        def nodeSourceLoaderService =  new NodeSourceLoaderService()
        def projectManagerService = Mock(ProjectManagerService)

        nodeSourceLoaderService.pluginService = pluginService
        nodeSourceLoaderService.frameworkService = frameWorkService
        nodeSourceLoaderService.projectManagerService = projectManagerService
        nodeSourceLoaderService.rundeckSpiBaseServicesProvider = Mock(Services)

        service.nodeSourceLoaderService = nodeSourceLoaderService
        service.frameworkService = frameWorkService


        frameWorkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                _ * getSourceForConfiguration(
                    'file', { args ->
                    args['file'] == '/tmp/test.xml'
                }
                ) >> modelSource
                _ * getSourceForConfiguration(
                    'file', { args ->
                    args['file'] != '/tmp/test.xml'
                }
                ) >> cacheModelsource
            }
            getResourceFormatGeneratorService() >> Mock(ResourceFormatGeneratorService) {
                _ * getGeneratorForFormat('resourcexml') >> Mock(ResourceFormatGenerator) {

                }
            }
        }

        pluginService.getRundeckPluginRegistry()>>Mock(PluginRegistry){
            retainConfigurePluginByName('file', _, _, _) >>
                    new ConfiguredPlugin(modelSourceFactory, [:], Closeables.closeableProvider(modelSourceFactory, null))
        }
        modelSourceFactory.createResourceModelSource(_,{args->
            args['file']=='/tmp/test.xml'
        }) >> modelSource

        when:
        def result1 = service.getNodes('test1')

        then:
        //cached first-run
        if (expectAsynch) {
            assert result1.nodes.nodeNames as List == []
        } else {
            assert result1.nodes != null
            assert null != result1.nodes.getNode('bnode')
            assert result1.nodes.nodeNames as List == ['bnode']
        }

        result1.doCache == true
        (expectAsynch ? 1 : 0) * service.nodeTaskExecutor.execute(_) >> { args ->
            //no op. do not call closure, simulates delay in loading nodes
        }
        (expectAsynch ? 0 : 1) * modelSource.getNodes() >> sourceNodes
        1 * cacheModelsource.getNodes() >> preloadedNodes

        where:
        defAsynch | projSynch | expectAsynch
        false     | null      | false
        true      | null      | true
        false     | true     | false
        false     | false      | true
        true      | true     | false
        true      | false      | true

    }

    def "get nodes with project cache without preload with forced synchronous behavior"( ) {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> false
            0 * _(*_)
        }
        INodeSet modelNodes = new NodeSetImpl()
        modelNodes.putNode(new NodeEntryImpl('anode'))

        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'resources.source.1.config.includeServerNode'        : 'true',

        ]
        properties['project.nodeCache.enabled'] = 'true'
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date()
        )
        def modelSource = Mock(ResourceModelSource)
        def modelSourceFactory = Mock(ResourceModelSourceFactory)
        def cacheModelsource = Mock(ResourceModelSource)

        def frameWorkService = Mock(FrameworkService)
        def pluginService = Mock(PluginService)
        def nodeSourceLoaderService =  new NodeSourceLoaderService()
        def projectManagerService = Mock(ProjectManagerService)

        nodeSourceLoaderService.pluginService = pluginService
        nodeSourceLoaderService.frameworkService = frameWorkService
        nodeSourceLoaderService.projectManagerService = projectManagerService
        nodeSourceLoaderService.rundeckSpiBaseServicesProvider = Mock(Services)

        service.nodeSourceLoaderService = nodeSourceLoaderService
        service.frameworkService = frameWorkService

        frameWorkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                2 * loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {

                _ * getSourceForConfiguration('file', {args->
                    args['file']!='/tmp/test.xml'
                }) >> cacheModelsource
            }
            getResourceFormatGeneratorService()>>Mock(ResourceFormatGeneratorService){
                _ * getGeneratorForFormat('resourcexml')>>Mock(ResourceFormatGenerator){

                }
            }
        }
        0 * pluginService.retainPlugin('file', _) >> Closeables.closeableProvider(modelSourceFactory)
        1 * pluginService.getRundeckPluginRegistry()>>Mock(PluginRegistry){
            1 * retainConfigurePluginByName('file', _, _, _) >>
            new ConfiguredPlugin(modelSourceFactory, [:], Closeables.closeableProvider(modelSourceFactory, null))
        }
        1 * modelSourceFactory.createResourceModelSource(_,{args->
            args['file']=='/tmp/test.xml'
        }) >> modelSource

        when:
        def result1 = service.getNodes('test1')
        def nodes1 = result1.getNodeSet()
        def result2 = service.getNodes('test1')
        def nodes2 = result2.getNodeSet()

        then:
        null != nodes1.getNode('anode')
        null != nodes2.getNode('anode')
        nodes1.nodeNames as List == ['anode']
        nodes2.nodeNames as List == ['anode']
        result1.doCache == true
        0 * service.nodeTaskExecutor.execute(_)>>{
            //never load model nodes
        }
        1 * modelSource.getNodes() >> modelNodes
        1 * cacheModelsource.getNodes() >> null

    }

    def "get nodes with project cache without preload with forced asynchronous behavior"( ) {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.frameworkService = Mock(FrameworkService)
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> true
            0 * _(*_)
        }
        INodeSet modelNodes = new NodeSetImpl()
        modelNodes.putNode(new NodeEntryImpl('anode'))

        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'resources.source.1.config.includeServerNode'        : 'true',

        ]
        properties['project.nodeCache.enabled'] = 'true'
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date()
        )
        def modelSource = Mock(ResourceModelSource)
        def cacheModelsource = Mock(ResourceModelSource)

        service.frameworkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                1 * loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                _ * getSourceForConfiguration('file', {args->
                    args['file']=='/tmp/test.xml'
                }) >> modelSource
                _ * getSourceForConfiguration('file', {args->
                    args['file']!='/tmp/test.xml'
                }) >> cacheModelsource
            }
            getResourceFormatGeneratorService()>>Mock(ResourceFormatGeneratorService){
                _ * getGeneratorForFormat('resourcexml')>>Mock(ResourceFormatGenerator){

                }
            }
        }
        when:
        def result1 = service.getNodes('test1')
        def nodes1 = result1.getNodeSet()
        def result2 = service.getNodes('test1')
        def nodes2 = result2.getNodeSet()

        then:
        null == nodes1
        null == nodes2
        result1.doCache == true
        1 * service.nodeTaskExecutor.execute(_)>>{
            //never load model nodes
        }
        0 * modelSource.getNodes() >> modelNodes
        1 * cacheModelsource.getNodes() >> null

    }

    def "no refresh while the background first load is running"() {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.frameworkService = Mock(FrameworkService)
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> true
        }
        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'project.nodeCache.enabled'                          : 'true',
                'project.nodeCache.delay'                            : '60',
        ]
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date(0)
        )
        def modelSource = Mock(ResourceModelSource)
        //needsReload reads the config modified time as a property, which PropsConfig.getProperty hides
        Date configModified = new Date(0)
        def reloadConfig = Stub(IRundeckProjectConfig) {
            hasProperty('project.nodeCache.delay') >> true
            getProperty('project.nodeCache.delay') >> '60'
            getConfigLastModifiedTime() >> { configModified }
        }
        service.frameworkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                loadProjectConfig('test1') >> projConfig
            }
            getProjectManager() >> Mock(ProjectManager) {
                loadProjectConfig('test1') >> reloadConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                getSourceForConfiguration('file', _) >> modelSource
            }
            getResourceFormatGeneratorService() >> Mock(ResourceFormatGeneratorService) {
                getGeneratorForFormat('resourcexml') >> Mock(ResourceFormatGenerator)
            }
        }
        service.afterPropertiesSet()
        def nodeSupport = Mock(ProjectNodeSupport)
        Runnable firstLoad = null

        when: "the first load is queued in the background"
        def result = service.getNodes('test1')

        then:
        1 * service.nodeTaskExecutor.execute(_) >> { args -> firstLoad = args[0] }
        result.loading

        when: "the cache refreshes while the first load runs"
        result.nodeSupport = nodeSupport
        service.nodeCache.refresh('test1')

        then: "the cached value is kept and not closed"
        !service.needsReload('test1', result)
        service.nodeCache.getIfPresent('test1').is(result)
        0 * nodeSupport.close()

        when: "the first load, started longer ago than the cache delay, finishes"
        long now = System.currentTimeMillis()
        result.cacheTime = new Date(now - 120000)
        firstLoad.run()

        then: "the cache delay counts from when it finished"
        !result.loading
        !service.needsReload('test1', result)

        when: "the project config was changed during the first load"
        configModified = new Date(now - 5000)

        then: "the change triggers a reload"
        service.needsReload('test1', result)
    }

    def "a load that started before an invalidation does not publish, whichever instance it runs on"() {
        given:
        def registry = metricsOn(['proj1'])
        INodeSet oldNodes = new NodeSetImpl()
        oldNodes.putNode(new NodeEntryImpl('old'))
        INodeSet newNodes = new NodeSetImpl()
        long startedBefore = service.projectNodeGeneration('proj1').value

        when: "the project is invalidated, then the replacement publishes first"
        service.refreshProjectNodes('proj1')
        long startedAfter = service.projectNodeGeneration('proj1').value
        service.recordProjectNodeCount('proj1', newNodes, startedAfter)

        and: "the load that started before the invalidation finishes late"
        service.recordProjectNodeCount('proj1', oldNodes, startedBefore)

        then: "the obsolete count does not overwrite the replacement's"
        startedAfter == startedBefore + 1
        registry.get(NodeService.PROJECT_NODES_GAUGE).tag('project', 'proj1').gauge().value() == 0d
    }

    def "a first load discarded by an invalidation does not record the gauges"() {
        given:
        service.nodeTaskExecutor = Mock(AsyncTaskExecutor)
        service.frameworkService = Mock(FrameworkService)
        service.meterRegistry = new SimpleMeterRegistry()
        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> true
            getBoolean('nodeService.nodeCache.firstLoadAsynch', false) >> true
            getBoolean(NodeService.PROJECT_NODES_METRICS_ENABLED, true) >> true
        }
        def properties = [
                'framework.var.dir'                                  : RESOURCE_TMP_DIR,
                'resources.source.1.type'                            : 'file',
                'resources.source.1.config.file'                     : '/tmp/test.xml',
                'resources.source.1.config.generateFileAutomatically': 'false',
                'project.nodeCache.enabled'                          : 'true',
        ]
        def projConfig = new PropsConfig(
                projectProperties: properties,
                properties: properties,
                name: 'test1',
                configLastModifiedTime: new Date(0)
        )
        def modelSource = Mock(ResourceModelSource) {
            getNodes() >> new NodeSetImpl()
        }
        service.frameworkService.getRundeckFramework() >> Mock(Framework) {
            getFrameworkProjectMgr() >> Mock(ProjectManager) {
                existsFrameworkProject('test1') >> true
                loadProjectConfig('test1') >> projConfig
            }
            getResourceModelSourceService() >> Mock(ResourceModelSourceService) {
                getSourceForConfiguration('file', _) >> modelSource
            }
            getResourceFormatGeneratorService() >> Mock(ResourceFormatGeneratorService) {
                getGeneratorForFormat('resourcexml') >> Mock(ResourceFormatGenerator)
            }
        }
        service.afterPropertiesSet()
        Runnable firstLoad = null

        when: "the first load is queued, then the cache invalidates it before it runs"
        def result = service.getNodes('test1')
        service.refreshProjectNodes('test1')
        firstLoad.run()

        then: "the obsolete load does not publish gauges"
        1 * service.nodeTaskExecutor.execute(_) >> { args -> firstLoad = args[0] }
        service.meterRegistry.find(NodeService.PROJECT_NODES_GAUGE).gauges().isEmpty()
    }

    def "project nodecache delay"(String confval, long expected) {
        given:
        def properties = [:]
        if (null != confval) {
            properties['project.nodeCache.delay'] = confval
        }
        def config = new PropsConfig(name: 'test1', properties: properties, projectProperties: properties)

        when:
        def result = service.projectNodeCacheDelayConfig(config)

        then:
        result == expected

        where:
        confval | expected
        '10'    | 10000
        null    | 30000
    }

    def "project nodecache enabled"(String confval, boolean expected) {
        given:
        def properties = [:]
        if (null != confval) {
            properties['project.nodeCache.enabled'] = confval
        }
        def config = new PropsConfig(name: 'test1', properties: properties, projectProperties: properties)

        when:
        def result = service.projectNodeCacheEnabledConfig(config)

        then:
        result == expected

        where:
        confval | expected
        'true'  | true
        'false' | false
        null    | true
    }

    def "is cache enabled for project"(String confval, boolean globalconfval, boolean expected) {
        given:
        def properties = [:]
        if (null != confval) {
            properties['project.nodeCache.enabled'] = confval
        }
        def config = new PropsConfig(name: 'test1', properties: properties, projectProperties: properties)

        service.configurationService = Mock(ConfigurationService) {
            getBoolean('nodeService.nodeCache.enabled', true) >> globalconfval
        }

        when:
        def result = service.isCacheEnabled(config)

        then:
        result == expected

        where:
        confval | globalconfval | expected
        'true'  | true          | true
        'true'  | false         | false
        'false' | true          | false
        'false' | false         | false
        null    | true          | true
        null    | false         | false
    }

    /**
     * Capture ProjectNodeSupport log messages at DEBUG and above while the closure runs. Same approach as
     * ProjectNodeSupportSpec.captureLogs in core; not shared because core has no test fixtures module.
     *
     * @return captured messages
     */
    private static List<String> captureProjectNodeSupportLogs(Closure action) {
        def name = ProjectNodeSupport.name
        def writer = new StringWriter()
        def ctx = (LoggerContext) LogManager.getContext(false)
        def config = ctx.getConfiguration()
        def appender = WriterAppender.newBuilder()
                .setName('NodeServiceSpecCapture')
                .setTarget(writer)
                .setLayout(PatternLayout.newBuilder().withPattern('%m%n').build())
                .build()
        appender.start()
        def loggerConfig = LoggerConfig.newBuilder()
                .withLoggerName(name)
                .withLevel(Level.DEBUG)
                .withAdditivity(false)
                .withConfig(config)
                .build()
        loggerConfig.addAppender(appender, Level.DEBUG, null)
        config.addLogger(name, loggerConfig)
        ctx.updateLoggers()
        try {
            action.call()
        } finally {
            config.removeLogger(name)
            ctx.updateLoggers()
            appender.stop()
        }
        writer.toString().readLines()
    }
}
