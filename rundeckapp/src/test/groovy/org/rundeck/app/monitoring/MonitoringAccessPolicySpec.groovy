package org.rundeck.app.monitoring

import com.dtolabs.rundeck.core.authentication.Username
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.core.auth.AuthConstants
import spock.lang.Specification
import spock.lang.Unroll

import javax.security.auth.Subject

/** Unit tests for {@link MonitoringAccessPolicy}. */
class MonitoringAccessPolicySpec extends Specification {

    private static Subject user() {
        new Subject(false, [new Username('someone')] as Set, [] as Set, [] as Set)
    }

    @Unroll
    def "#who gives #expected"() {
        given:
        def processor = Mock(AppAuthContextProcessor) {
            getAuthContextForSubject(_) >> Mock(UserAndRolesAuthContext)
            authorizeApplicationResourceAny(_, AuthConstants.RESOURCE_TYPE_SYSTEM, _) >> admin
        }

        expect:
        MonitoringAccessPolicy.decide(subject, processor) == expected

        where:
        who             | subject         | admin | expected
        'no subject'    | null            | false | MonitoringAccessPolicy.Access.UNAUTHENTICATED
        'empty subject' | new Subject()   | true  | MonitoringAccessPolicy.Access.UNAUTHENTICATED
        'plain user'    | user()          | false | MonitoringAccessPolicy.Access.FORBIDDEN
        'admin'         | user()          | true  | MonitoringAccessPolicy.Access.ALLOWED
    }

    def "admin check asks for the system admin or app_admin action"() {
        given:
        def ctx = Mock(UserAndRolesAuthContext)
        def processor = Mock(AppAuthContextProcessor)

        when:
        MonitoringAccessPolicy.decide(user(), processor)

        then:
        1 * processor.getAuthContextForSubject(_) >> ctx
        1 * processor.authorizeApplicationResourceAny(
            ctx, AuthConstants.RESOURCE_TYPE_SYSTEM, [AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) >> true
    }
}
