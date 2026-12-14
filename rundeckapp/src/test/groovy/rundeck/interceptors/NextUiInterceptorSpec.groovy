package rundeck.interceptors

import grails.testing.web.interceptor.InterceptorUnitTest
import jakarta.servlet.http.Cookie
import rundeck.services.feature.FeatureService
import spock.lang.Specification
import spock.lang.Unroll


class NextUiInterceptorSpec extends Specification implements InterceptorUnitTest<NextUiInterceptor> {

    def setup() {
        interceptor.featureService = Mock(FeatureService)
    }

    def cleanup() {
    }

    @Unroll
    void "Test nextUi interceptor matches #controller:#action"() {
        when: "A request matches the interceptor"
            withRequest(controller: controller, action: action)

        then: "The interceptor does match"
            interceptor.doesMatch() == shouldMatch

        where:
            controller           | action                  | shouldMatch
            'scheduledExecution' | 'update'                | true
            'scheduledExecution' | 'save'                  | true
            'scheduledExecution' | 'edit'                  | true
            'scheduledExecution' | 'create'                | true
            'scheduledExecution' | 'copy'                  | true
            'scheduledExecution' | 'createFromExecution'   | true
            'scheduledExecution' | 'show'                  | false
            'scheduledExecution' | 'delete'                | false
            'menu'               | 'jobs'                  | true
            'menu'               | 'home'                  | true
            'menu'               | 'createProjectAclFile'  | true
            'menu'               | 'saveProjectAclFile'    | true
            'menu'               | 'index'                 | false
            'menu'               | 'projectHome'           | false
            'user'               | 'list'                  | true
            'user'               | 'edit'                  | false
            'other'              | 'someAction'            | false
    }

    void "Test nextUi interceptor sets nextUiCapable request attribute"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> false
            }

        when:
            withRequest(controller: 'menu', action: 'jobs')
            boolean result = interceptor.before()

        then:
            result == true
            request.getAttribute('nextUiCapable') == true
    }

    @Unroll
    void "Test nextUi param logic: systemEnabled=#systemEnabled, cookie=#cookieValue -> nextUi=#expectedNextUi"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> systemEnabled
            }
            if (cookieValue != null) {
                request.cookies = [new Cookie('nextUi', cookieValue)] as Cookie[]
            }

        when:
            withRequest(controller: 'menu', action: 'jobs')
            boolean result = interceptor.before()

        then:
            result == true
            request.getAttribute('nextUiCapable') == true
            if (expectedNextUi == null) {
                params.nextUi == null || !params.containsKey('nextUi')
            } else {
                params.nextUi == expectedNextUi
            }

        where:
            systemEnabled | cookieValue | expectedNextUi
            true          | 'false'     | false          // User explicitly disabled - respect preference
            true          | 'true'      | true           // User explicitly enabled
            true          | null        | true           // System enabled, no cookie - default to true
            false         | 'false'     | false          // User disabled
            false         | 'true'      | true           // User enabled
            false         | null        | null           // Nothing enabled - stays unset
    }

    void "Test cookie 'false' overrides system flag"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> true
            }
            request.cookies = [new Cookie('nextUi', 'false')] as Cookie[]

        when:
            withRequest(controller: 'scheduledExecution', action: 'edit')
            boolean result = interceptor.before()

        then:
            result == true
            params.nextUi == false
    }

    void "Test system flag enables nextUi when no cookie set"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> true
            }
            request.cookies = [] as Cookie[]

        when:
            withRequest(controller: 'menu', action: 'home')
            boolean result = interceptor.before()

        then:
            result == true
            params.nextUi == true
    }

    void "Test nextUi stays unset when system flag disabled and no cookie"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> false
            }
            request.cookies = [] as Cookie[]

        when:
            withRequest(controller: 'scheduledExecution', action: 'create')
            boolean result = interceptor.before()

        then:
            result == true
            params.nextUi == null || !params.containsKey('nextUi')
    }

    /**
     * The system flag takes precedence over a URL nextUi=false when no cookie is set.
     */
    void "Test system flag overrides URL nextUi=false when no cookie set"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('nextUiMode') >> true
            }

        when:
            params.nextUi = 'false'
            withRequest(controller: 'scheduledExecution', action: 'create')
            interceptor.before()

        then:
            params.nextUi == true
    }

    void "Test interceptor always returns true from before()"() {
        given:
            interceptor.featureService = Mock(FeatureService)

        when:
            withRequest(controller: 'menu', action: 'jobs')
            boolean result = interceptor.before()

        then:
            result == true
    }

    void "Test after() returns true"() {
        when:
            boolean result = interceptor.after()

        then:
            result == true
    }

    @Unroll
    void "Test alphaUi-gated action #action when alphaUi=#alphaEnabled and cookie=#cookieValue"() {
        given:
            interceptor.featureService = Mock(FeatureService) {
                featurePresent('alphaUi') >> alphaEnabled
                featurePresent('nextUiMode') >> false
            }
            if (cookieValue != null) {
                request.cookies = [new Cookie('nextUi', cookieValue)] as Cookie[]
            }

        when:
            params.nextUi = 'true'
            withRequest(controller: 'menu', action: action)
            request.setAttribute('org.grails.CONTROLLER_NAME_ATTRIBUTE', 'menu')
            request.setAttribute('org.grails.ACTION_NAME_ATTRIBUTE', action)
            boolean result = interceptor.before()

        then:
            result == true
            request.getAttribute('nextUiCapable') == expectedCapable
            params.nextUi == expectedNextUi

        where:
            action                 | alphaEnabled | cookieValue | expectedCapable | expectedNextUi
            'createProjectAclFile' | false        | 'true'      | null            | false
            'saveProjectAclFile'   | false        | 'true'      | null            | false
            'createProjectAclFile' | true         | 'true'      | true            | true
            'saveProjectAclFile'   | true         | 'false'     | true            | false
    }
}
