package rundeck.services.audit

import com.codahale.metrics.Counter
import com.dtolabs.rundeck.core.audit.ActionTypes
import com.dtolabs.rundeck.core.audit.AuditEvent
import com.dtolabs.rundeck.core.audit.ResourceTypes
import com.dtolabs.rundeck.core.common.IFramework
import com.dtolabs.rundeck.plugins.audit.AuditEventListener
import grails.testing.services.ServiceUnitTest
import org.grails.plugins.metricsweb.MetricService
import org.grails.spring.beans.factory.InstanceFactoryBean
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent
import org.springframework.security.authentication.event.AuthenticationFailureServiceExceptionEvent
import org.springframework.security.authentication.event.AuthenticationSuccessEvent
import org.springframework.security.core.Authentication
import com.dtolabs.rundeck.core.authentication.Group
import com.dtolabs.rundeck.core.authentication.Username
import org.grails.web.servlet.mvc.GrailsWebRequest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.context.request.RequestContextHolder
import javax.security.auth.Subject
import rundeck.services.FrameworkService
import rundeck.services.PluginService
import spock.lang.Specification
import spock.lang.Unroll

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.security.Principal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AuditEventsServiceSpec extends Specification implements ServiceUnitTest<AuditEventsService> {

    @Unroll
    def "test extract username"() {
        when:
        def result = AuditEventsService.extractUsername(auth)

        then:
        expect == result

        where:
        expect  | auth
        null    | null
        null    | new UsernamePasswordAuthenticationToken(null,null)
        ""      | new UsernamePasswordAuthenticationToken("",null)
        "admin" | new UsernamePasswordAuthenticationToken("admin",null)
        "admin" | new UsernamePasswordAuthenticationToken(new Principal() {
            @Override
            String getName() {
                return "admin"
            }
        }, null)
    }

    def "Test event builder data cloning"() {
        given:
        defineBeans {
            metricService(InstanceFactoryBean, Mock(MetricService))
        }
        def user = "MockUsername"
        def roleList = ["admin", "user", "test"]
        def uuid = "11111111-1111-0000-0000-111111111111"
        def frameMock = Mock(FrameworkService) {
            getServerUUID() >> {uuid}
            getServerHostname() >> { "server" }
        }

        when:
        service.frameworkService = frameMock
        def builder = service.eventBuilder()
                .setUsername(user)
                .setUserRoles(roleList)
                .setActionType(ActionTypes.LOGIN_SUCCESS)
                .setResourceType(ResourceTypes.USER)
                .setResourceName(user)

        def event1 = builder.build()
        def event2 = builder.build()

        then:
        !event1.is(event2)
        event1.userInfo.username == user
        event2.userInfo.username == user
        !event1.userInfo.userRoles.is(event2.userInfo.userRoles)
        event1.userInfo.userRoles == roleList
        event2.userInfo.userRoles == roleList
        event1.requestInfo.serverUUID == uuid
        event2.requestInfo.serverUUID == uuid

    }

    def "Test dispatching through executor"() {
        def receivedEvent = null
        def invocations = 0

        given:
        defineBeans {
            metricService(InstanceFactoryBean, Mock(MetricService))
        }
        def user = "MockUsername"
        def roleList = ["admin", "user", "test"]
        def uuid = "11111111-1111-0000-0000-111111111111"
        def frameMock = Mock(FrameworkService) {
            getServerUUID() >> {uuid}
            getServerHostname() >> { "server" }
        }
        service.frameworkService = frameMock
        // Disable search of installed plugins.
        service.installedPlugins = new HashMap<>()

            CountDownLatch latch=new CountDownLatch(1)
        when:
        service.addListener(new AuditEventListener() {
            @Override
            void onEvent(AuditEvent event) {
                receivedEvent = event
                invocations++
                latch.countDown()
            }
        })
        service.eventBuilder()
                .setUsername(user)
                .setUserRoles(roleList)
                .setActionType(ActionTypes.LOGIN_SUCCESS)
                .setResourceType(ResourceTypes.USER)
                .setResourceName(user)
                .publish()
        // Wait for async process to finish
        latch.await(3, TimeUnit.SECONDS)

        then:
        invocations == 1
        receivedEvent instanceof AuditEvent
        receivedEvent.userInfo.username == user
        !receivedEvent.userInfo.userRoles.is(roleList)
        receivedEvent.userInfo.userRoles == roleList
        receivedEvent.requestInfo.serverUUID == uuid
    }

    def "JAAS login failure dispatches LOGIN_FAILED audit event"() {
        given:
        defineBeans {
            frameworkService(InstanceFactoryBean, Mock(FrameworkService) {
                getServerUUID() >> "serverUUID"
                getServerHostname() >> "serverHostname"
                pluginService >> Mock(PluginService) {
                    listPluginDescriptions(_) >> []
                }
            })
            metricService(InstanceFactoryBean, Mock(MetricService) {
                counter("userLogin", "success") >> Mock(Counter)
                counter("userLogin", "failure") >> Mock(Counter)
                counter("userLogout", "success") >> Mock(Counter)
            })
        }
        service.installedPlugins = new HashMap<>()
        def receivedEvent = null
        CountDownLatch latch = new CountDownLatch(1)
        service.addListener(new AuditEventListener() {
            @Override
            void onEvent(AuditEvent event) {
                receivedEvent = event
                latch.countDown()
            }
        })

        when:
        service.handleAuthenticationServiceExceptionFailureEvent(
            Stub(AuthenticationFailureServiceExceptionEvent) {
                getAuthentication() >> new UsernamePasswordAuthenticationToken("baduser", "pw")
            })
        latch.await(3, TimeUnit.SECONDS)

        then:
        receivedEvent?.actionType == ActionTypes.LOGIN_FAILED
        receivedEvent?.userInfo?.username == "baduser"
    }

    def "JAAS login failure increments userLogin.failure counter"() {
        given:
        def failureCounter = Mock(Counter) {
            1 * inc()
        }
        defineBeans {
            frameworkService(InstanceFactoryBean, Mock(FrameworkService) {
                getServerUUID() >> "serverUUID"
                getServerHostname() >> "serverHostname"
                pluginService >> Mock(PluginService) {
                    listPluginDescriptions(_) >> []
                }
            })
            metricService(InstanceFactoryBean, Mock(MetricService) {
                counter("userLogin", "success") >> Mock(Counter)
                counter("userLogin", "failure") >> failureCounter
                counter("userLogout", "success") >> Mock(Counter)
            })
        }
        service.installedPlugins = new HashMap<>()

        when:
        service.handleAuthenticationServiceExceptionFailureEvent(
            Stub(AuthenticationFailureServiceExceptionEvent) {
                getAuthentication() >> new UsernamePasswordAuthenticationToken("baduser", "pw")
            })

        then:
        noExceptionThrown()
    }

    def "test metric counters"() {
        given:
        defineBeans {
            frameworkService(InstanceFactoryBean, Mock(FrameworkService) {
                getServerUUID() >> "serverUUID"
                getServerHostname() >> "serverHostname"
                pluginService >> Mock(PluginService) {
                    listPluginDescriptions(_) >> []
                }
            })
            metricService(InstanceFactoryBean, Mock(MetricService) {
                counter("userLogin", "success") >> Mock(Counter) {
                    1 * inc()
                }
                counter("userLogin", "failure") >> Mock(Counter) {
                    1 * inc()
                }
                counter("userLogout", "success") >> Mock(Counter) {
                    1 * inc()
                }
            })
        }

        when:
        service.handleAuthenticationSuccessEvent(Stub(AuthenticationSuccessEvent) {
            getAuthentication() >> new UsernamePasswordAuthenticationToken("admin", "admin")
        })
        service.handleAuthenticationFailureEvent(Stub(AuthenticationFailureBadCredentialsEvent){
            getAuthentication() >> new UsernamePasswordAuthenticationToken("admin", "admin")
        })
        service.logout(Stub(HttpServletRequest), Stub(HttpServletResponse), new UsernamePasswordAuthenticationToken("admin", "admin"))

        then:
        noExceptionThrown()

    }


    /** Binds a request that API token authentication has handled: attributes only, no security context. */
    private MockHttpServletRequest bindTokenRequest(String user, List<String> roles) {
        def req = new MockHttpServletRequest()
        req.setAttribute('authenticatedUser', user)
        def subject = new Subject()
        subject.principals << new Username(user)
        roles.each { subject.principals << new Group(it) }
        req.setAttribute('subject', subject)
        RequestContextHolder.setRequestAttributes(
                new GrailsWebRequest(req, new MockHttpServletResponse(), new MockServletContext())
        )
        return req
    }

    def cleanup() {
        RequestContextHolder.resetRequestAttributes()
        SecurityContextHolder.clearContext()
    }

    def "resolveCurrentActor uses the request user when token auth left the security context empty"() {
        given:
        bindTokenRequest('tokenowner', ['admin', 'ops'])

        when:
        def actor = service.resolveCurrentActor()

        then:
        actor.username == 'tokenowner'
        actor.roles.toSet() == ['admin', 'ops'].toSet()
    }

    def "resolveCurrentActor ignores an anonymous security context and uses the request user"() {
        given:
        bindTokenRequest('tokenowner', ['admin'])
        SecurityContextHolder.context.authentication = new AnonymousAuthenticationToken(
                'key', '__grails.anonymous.user__', AuthorityUtils.createAuthorityList('ROLE_ANONYMOUS')
        )

        when:
        def actor = service.resolveCurrentActor()

        then:
        actor.username == 'tokenowner'
    }

    def "resolveCurrentActor prefers an authenticated session user"() {
        given:
        bindTokenRequest('tokenowner', ['admin'])
        SecurityContextHolder.context.authentication = new UsernamePasswordAuthenticationToken(
                'sessionuser', 'x', AuthorityUtils.createAuthorityList('user')
        )

        when:
        def actor = service.resolveCurrentActor()

        then:
        actor.username == 'sessionuser'
        actor.roles == ['user']
    }

    def "resolveCurrentActor is null with no context and no request user"() {
        expect:
        service.resolveCurrentActor() == null
    }

    def "a job audit event published during a token request carries the token owner, not anonymous"() {
        given:
        defineBeans {
            metricService(InstanceFactoryBean, Mock(MetricService))
        }
        service.frameworkService = Mock(FrameworkService) {
            getServerUUID() >> 'uuid'
            getServerHostname() >> 'server'
        }
        service.installedPlugins = new HashMap<>()
        bindTokenRequest('tokenowner', ['admin'])
        SecurityContextHolder.context.authentication = new AnonymousAuthenticationToken(
                'key', '__grails.anonymous.user__', AuthorityUtils.createAuthorityList('ROLE_ANONYMOUS')
        )
        AuditEvent received = null
        def latch = new CountDownLatch(1)
        service.addListener(new AuditEventListener() {
            @Override
            void onEvent(AuditEvent event) {
                received = event
                latch.countDown()
            }
        })

        when:
        service.eventBuilder()
                .setResourceType(ResourceTypes.JOB)
                .setActionType(ActionTypes.DELETE)
                .setResourceName('p:uuid:job')
                .publish()
        latch.await(3, TimeUnit.SECONDS)

        then:
        received.userInfo.username == 'tokenowner'
        received.userInfo.userRoles == ['admin']
    }

    def "the audit.job.update subscriber uses the user captured on the request thread"() {
        given:
        defineBeans {
            metricService(InstanceFactoryBean, Mock(MetricService))
        }
        service.frameworkService = Mock(FrameworkService) {
            getServerUUID() >> 'uuid'
            getServerHostname() >> 'server'
        }
        service.installedPlugins = new HashMap<>()
        // no request and no security context here: the subscriber thread has neither
        AuditEvent received = null
        def latch = new CountDownLatch(1)
        service.addListener(new AuditEventListener() {
            @Override
            void onEvent(AuditEvent event) {
                received = event
                latch.countDown()
            }
        })

        when:
        service.publishJobUpdateEvent(new JobUpdateAuditEvent(
                jobUuid: 'u', project: 'p', fullName: 'j', isnew: true, username: 'tokenowner', userRoles: ['admin']
        ))
        latch.await(3, TimeUnit.SECONDS)

        then:
        received.actionType == ActionTypes.CREATE
        received.userInfo.username == 'tokenowner'
        received.userInfo.userRoles == ['admin']
    }
}
