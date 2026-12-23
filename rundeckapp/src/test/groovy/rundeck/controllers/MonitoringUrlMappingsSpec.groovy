package rundeck.controllers

import grails.testing.web.UrlMappingsUnitTest
import rundeckapp.UrlMappings
import spock.lang.Specification
import spock.lang.Unroll

class MonitoringUrlMappingsSpec extends Specification implements UrlMappingsUnitTest<UrlMappings> {

    def setup() {
        mockController(MonitoringController)
    }

    @Unroll
    def "#url reaches the #expectedAction action"() {
        when:
        def matches = urlMappingsHolder.matchAll(url)

        then:
        matches[0].controllerName == 'monitoring'
        matches[0].actionName == expectedAction
        matches[0].parameters.name == expectedName

        where:
        url                                          | expectedAction | expectedName
        '/monitoring/metrics'                        | 'metrics'      | null
        '/monitoring/metrics/jvm.memory.used'        | 'metric'       | 'jvm.memory.used'
        '/monitoring/metrics/application.ready.time' | 'metric'       | 'application.ready.time'
    }
}
