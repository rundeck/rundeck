package rundeck.controllers

import com.dtolabs.rundeck.core.authentication.Username
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.config.Features
import grails.testing.web.controllers.ControllerUnitTest
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.springframework.context.ApplicationContext
import rundeck.services.ConfigurationService
import rundeck.services.MonitoringEndpointService
import rundeck.services.feature.FeatureService
import spock.lang.Specification

import javax.security.auth.Subject

/**
 * Access control of {@code /monitoring/*}.
 *
 * Data endpoints stay anonymous unless {@code rundeck.feature.monitoringAuth.enabled} is on.
 * Health stays anonymous either way. A disabled endpoint answers 404 before auth.
 */
class MonitoringControllerSpec extends Specification implements ControllerUnitTest<MonitoringController> {

    /** Mirrors {@code rundeck.feature.monitoringAuth.enabled}. Off unless a test turns it on. */
    boolean monitoringAuth = false

    def setup() {
        MeterRegistry registry = new SimpleMeterRegistry()
        registry.counter('jvm.memory.used')
        def promRegistry = new Object() {
            String scrape() {
                return "# HELP jvm_memory_used_bytes test\n# TYPE jvm_memory_used_bytes gauge\n"
            }
        }
        ApplicationContext applicationContext = Mock(ApplicationContext) {
            getBean(MeterRegistry) >> registry
            getBean('prometheusMeterRegistry') >> promRegistry
        }
        controller.monitoringEndpointService = new MonitoringEndpointService(
            applicationContext: applicationContext,
            grailsApplication: grailsApplication,
            configurationService: Mock(ConfigurationService) {
                getBoolean('metrics.monitoring.enabled', true) >> { String name, boolean defaultValue ->
                    config.rundeck.metrics.monitoring.enabled != false
                }
            }
        )
        controller.featureService = Mock(FeatureService) {
            featurePresent(Features.MONITORING_AUTH, false) >> { Features feature, boolean defaultEnabled ->
                monitoringAuth
            }
        }
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubject(_) >> Mock(UserAndRolesAuthContext)
            authorizeApplicationResourceAny(_, _, _) >> { session.getAttribute('isAdmin') == true }
        }
    }

    def cleanup() {
        // the application config is shared between features of this spec
        config.rundeck.metrics.monitoring.enabled = true
        monitoringAuth = false
    }

    private void login(boolean admin) {
        session.setAttribute('subject', new Subject(false, [new Username('u')] as Set, [] as Set, [] as Set))
        session.setAttribute('isAdmin', admin)
    }

    def "anonymous reads #action when monitoringAuth is off"() {
        when:
            controller."$action"()

        then:
            response.status == 200

        where:
            action << ['metrics', 'prometheus', 'threaddump', 'info']
    }

    def "anonymous is sent to login on #action when monitoringAuth is on"() {
        given:
            monitoringAuth = true

        when:
            controller."$action"()

        then:
            response.redirectedUrl == '/user/login'

        where:
            action << ['metrics', 'prometheus', 'threaddump', 'info']
    }

    def "non admin gets 403 on #action when monitoringAuth is on"() {
        given:
            monitoringAuth = true
            login(false)

        when:
            controller."$action"()

        then:
            response.status == 403

        where:
            action << ['metrics', 'prometheus', 'threaddump', 'info']
    }

    def "admin reads the metric list and the thread dump when monitoringAuth is on"() {
        given:
            monitoringAuth = true
            login(true)

        when:
            controller.metrics()

        then:
            response.status == 200
            response.json.names.contains('jvm.memory.used')

        when:
            response.reset()
            controller.threaddump()

        then:
            response.status == 200
            response.text.contains('Thread')
    }

    def "disabled monitoring still answers 404 before any auth check"() {
        given:
            monitoringAuth = true
            config.rundeck.metrics.monitoring.enabled = false

        when:
            controller.threaddump()

        then:
            response.status == 404
            response.redirectedUrl == null
    }

    def "health stays open without a user"() {
        given:
            monitoringAuth = true

        when:
            controller.health()

        then:
            response.status == 200
            response.text.contains('UP')
    }
}
