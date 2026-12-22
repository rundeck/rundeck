package rundeck.interceptors

import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.Timer
import com.dtolabs.rundeck.app.api.ApiMarshallerRegistrar
import com.dtolabs.rundeck.app.api.ApiVersions
import grails.testing.web.interceptor.InterceptorUnitTest
import org.grails.plugins.web.servlet.mvc.ValidResponseHandler
import org.grails.spring.beans.factory.InstanceFactoryBean
import org.grails.web.converters.configuration.ConvertersConfigurationHolder
import org.grails.web.servlet.mvc.SynchronizerTokensHolder
import org.springframework.context.MessageSource
import rundeck.controllers.TokenVerifierController
import rundeck.services.ApiService
import spock.lang.Specification

import jakarta.servlet.http.HttpServletResponse

class ApiVersionInterceptorSpec extends Specification implements InterceptorUnitTest<ApiVersionInterceptor> {

    def setup() {
        def mockMetric = Mock(MetricRegistry){
            _ * timer(_)>>Mock(Timer){

            }
        }
        def mockToken = Mock(TokenVerifierController)
        def apiServiceMock = Mock(ApiService)
        def msgSrc = Mock(MessageSource)
        defineBeans {
            metricRegistry(InstanceFactoryBean,mockMetric)
            tokenVerifierController(InstanceFactoryBean,mockToken)
            apiService(InstanceFactoryBean, apiServiceMock)
            delegate.'messageSource'(InstanceFactoryBean, msgSrc)
        }
    }

    def cleanup() {

    }

    void "Test apiVersion interceptor matching"() {
        when:"A request matches the interceptor"
            withRequest(uri:"/api/apiVersion")

        then:"The interceptor does match"
            interceptor.doesMatch()
    }

    void "Valid sync tokens allow api access"() {
        given:
        def tkController = Mock(TokenVerifierController)
        interceptor.tokenVerifierController = tkController


        ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
        apiMarshallerRegistrar.registerApiMarshallers()
        when:
            params[SynchronizerTokensHolder.TOKEN_KEY] = "token"
            params[SynchronizerTokensHolder.TOKEN_URI] = "/"
            request.method = "POST"
            params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
            boolean allowed = interceptor.before()

        then:
            allowed

        and:
            1 * tkController.withForm({cls -> cls.call() }) >> new ValidResponseHandler()
            1 * tkController.refreshTokens()

    }

    void "api access before marshallers registered causes 503"() {
        given:
            ConvertersConfigurationHolder.clear()

        when:
            request.method = "GET"
            params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
            boolean allowed = interceptor.before()

        then:
            allowed
            request.apiVersionStatusNotReady

    }

    void "Invalid sync tokens do not allow api access"() {
        given:

        ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
        apiMarshallerRegistrar.registerApiMarshallers()
        when:
        request.remoteUser = "LoggedIn"
        session.api_access_allowed = false //This is set by ApiAccessInterceptor which fires before this interceptor
        params[SynchronizerTokensHolder.TOKEN_KEY] = "invalidtoken"
        params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
        boolean allowed = interceptor.before()

        then:
        !allowed
        session.api_access_allowed == false

    }

    void "missing api version is rejected with an explicit 400"() {
        given: "a request that carries no api_version"
            ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
            apiMarshallerRegistrar.registerApiMarshallers()
            def apiServiceMock = Mock(ApiService)
            interceptor.apiService = apiServiceMock
            // this branch is the only one that reaches logDetail() and AA_TimerInterceptor
            // .afterRequest(), both of which stop a timer. One is created by before() itself,
            // the other is normally left on the request by AA_TimerInterceptor, which does not
            // run in an interceptor unit test -- so it has to be staged here.
            interceptor.metricRegistry = Mock(MetricRegistry) {
                _ * timer(_) >> Mock(Timer) { _ * time() >> Mock(Timer.Context) }
            }
            request[AA_TimerInterceptor._METRICS_TIMER] = Mock(Timer.Context)
            request[AA_TimerInterceptor._TIMER] = System.currentTimeMillis()
            request[AA_TimerInterceptor._REQ_URI] = '/api/project/test'
            request[AA_TimerInterceptor._REPORTS] = []

        when:
            request.method = "GET"
            boolean allowed = interceptor.before()

        then: "the request is rejected and the error carries a 400, not the default 200"
            !allowed
            1 * apiServiceMock.renderErrorFormat(_, { Map error ->
                error.status == HttpServletResponse.SC_BAD_REQUEST &&
                        error.code == 'api.error.api-version.required'
            })
    }

    /**
     * An unauthenticated non-GET request to /api/** must NOT latch
     * api_access_allowed to true (prevents a cross-site POST from priming the
     * session before login).
     */
    void "Unauthenticated api request does not enable api access"() {
        given:

        ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
        apiMarshallerRegistrar.registerApiMarshallers()
        when:
        //no request.remoteUser: the request is unauthenticated
        request.method = "POST"
        params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
        interceptor.before()

        then:
        session.api_access_allowed != true

    }

    /**
     * A request that already carries an authenticated principal (form/container
     * auth sets request.remoteUser) still enables api_access_allowed when no
     * latch exists yet.
     */
    void "Request with authenticated remoteUser still enables api access"() {
        given:

        ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
        apiMarshallerRegistrar.registerApiMarshallers()
        when:
        request.remoteUser = "LoggedIn"
        request.method = "POST"
        params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
        interceptor.before()

        then:
        session.api_access_allowed == true

    }

    /**
     * A token API client is authenticated later by SetUserInterceptor (which sets
     * request.authenticatedUser, not remoteUser), so here request.remoteUser is
     * null. It must still pass through as a versioned API request without needing
     * the session latch to be set.
     */
    void "Token api request without remoteUser is allowed through"() {
        given:

        ApiMarshallerRegistrar apiMarshallerRegistrar = new ApiMarshallerRegistrar()
        apiMarshallerRegistrar.registerApiMarshallers()
        when:
        //no request.remoteUser: token auth has not run yet at this interceptor
        request.method = "POST"
        params.api_version = ApiVersions.API_CURRENT_VERSION.toString()
        boolean allowed = interceptor.before()

        then:
        allowed
        request.api_version != null
        session.api_access_allowed != true

    }
}
