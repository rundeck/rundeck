package rundeck.controllers

import com.dtolabs.rundeck.core.authentication.Username
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import grails.testing.web.controllers.ControllerUnitTest
import groovy.json.JsonSlurper
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.springframework.context.ApplicationContext
import spock.lang.Specification

import javax.security.auth.Subject
import java.util.function.Supplier

/** Access control of the sensitive /monitoring endpoints. */
class MonitoringControllerSpec extends Specification implements ControllerUnitTest<MonitoringController> {

    def setup() {
        controller.applicationContext = Mock(ApplicationContext) {
            getBean(MeterRegistry) >> new SimpleMeterRegistry()
        }
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubject(_) >> Mock(UserAndRolesAuthContext)
            authorizeApplicationResourceAny(_, _, _) >> { session.getAttribute('isAdmin') == true }
        }
    }

    def cleanup() {
        // the application config is shared between features of this spec
        config.rundeck.metrics.monitoring.enabled = true
    }

    private void login(boolean admin) {
        session.setAttribute('subject', new Subject(false, [new Username('u')] as Set, [] as Set, [] as Set))
        session.setAttribute('isAdmin', admin)
    }

    def "anonymous gets 401 on #action by default"() {
        when:
        controller."$action"()

        then:
        response.status == 401

        where:
        action << ['metrics', 'metric', 'prometheus', 'threaddump']
    }

    def "non admin gets 403 on #action"() {
        given:
        login(false)

        when:
        controller."$action"()

        then:
        response.status == 403

        where:
        action << ['metrics', 'metric', 'prometheus', 'threaddump']
    }

    def "admin reads the metric list and the thread dump"() {
        given:
        login(true)

        when:
        controller.metrics()

        then:
        response.status == 200
        response.json.names != null

        when:
        response.reset()
        controller.threaddump()

        then:
        response.status == 200
        response.text.contains('Thread')
    }

    def "admin reads a single metric"() {
        given:
        login(true)
        def registry = new SimpleMeterRegistry()
        registry.counter('test.requests.total', 'area', 'heap').increment(2)
        registry.counter('test.requests.total', 'area', 'nonheap').increment(3)
        controller.applicationContext = Mock(ApplicationContext) {
            getBean(MeterRegistry) >> registry
        }
        params.name = 'test.requests.total'

        when:
        controller.metric()

        then:
        response.status == 200
        response.json.name == 'test.requests.total'
        response.json.measurements.size() == 1
        response.json.measurements[0].statistic == 'COUNT'
        response.json.measurements[0].value == 5
        response.json.availableTags.size() == 1
        response.json.availableTags[0].tag == 'area'
        response.json.availableTags[0].values.sort() == ['heap', 'nonheap']
    }

    def "a metric without a numeric value still renders valid JSON"() {
        given:
        login(true)
        def registry = new SimpleMeterRegistry()
        Gauge.builder('test.gauge', { Double.NaN } as Supplier<Number>).register(registry)
        controller.applicationContext = Mock(ApplicationContext) {
            getBean(MeterRegistry) >> registry
        }
        params.name = 'test.gauge'

        when:
        controller.metric()

        then:
        response.status == 200
        new JsonSlurper().parseText(response.text).measurements == [[statistic: 'VALUE', value: 'NaN']]
    }

    def "unknown metric name gets 404"() {
        given:
        login(true)
        params.name = 'no.such.metric'

        when:
        controller.metric()

        then:
        response.status == 404
        response.json.error == 'Metric not found'
    }

    def "disabled monitoring still answers 404 before any auth check"() {
        given:
        config.rundeck.metrics.monitoring.enabled = false

        when:
        controller.threaddump()

        then:
        response.status == 404
    }

    def "health stays open without a user"() {
        when:
        controller.health()

        then:
        response.status == 200
    }
}
