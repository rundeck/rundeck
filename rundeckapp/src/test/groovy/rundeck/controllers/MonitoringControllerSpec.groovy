package rundeck.controllers

import com.dtolabs.rundeck.core.authentication.Username
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import grails.testing.web.controllers.ControllerUnitTest
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.springframework.context.ApplicationContext
import spock.lang.Specification

import javax.security.auth.Subject

/** Access control of the sensitive /monitoring endpoints. */
class MonitoringControllerSpec extends Specification implements ControllerUnitTest<MonitoringController> {

    def setup() {
        controller.applicationContext = Mock(ApplicationContext) {
            getBean(io.micrometer.core.instrument.MeterRegistry) >> new SimpleMeterRegistry()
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
        action << ['metrics', 'prometheus', 'threaddump']
    }

    def "non admin gets 403 on #action"() {
        given:
        login(false)

        when:
        controller."$action"()

        then:
        response.status == 403

        where:
        action << ['metrics', 'prometheus', 'threaddump']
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
