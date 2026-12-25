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
package rundeck.controllers

import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import grails.testing.web.controllers.ControllerUnitTest
import org.rundeck.app.authorization.domain.AppAuthorizer
import org.rundeck.app.data.model.v1.user.RdUser
import org.rundeck.app.data.providers.v1.authtoken.TokenDataProvider
import org.rundeck.core.auth.app.type.AuthorizingAppType
import rundeck.services.ApiService
import rundeck.services.UserService
import spock.lang.Specification
import spock.lang.Unroll

import javax.security.auth.Subject

/**
 * Covers the token expiration hint that {@link UserController#profile()} puts in its model.
 * The hint must use the self-service cap only when the viewer is authorized solely via
 * generate_user_token.
 */
class UserControllerProfileSpec extends Specification implements ControllerUnitTest<UserController> {

    @Unroll
    def "profile tokenMaxExpiration uses cap for selfOnly=#selfOnly"() {
        given:
        def authContext = Mock(UserAndRolesAuthContext) {
            getRoles() >> (['user'] as Set)
        }
        def user = Mock(RdUser) {
            getLogin() >> 'bob'
        }
        session.user = 'bob'
        session.subject = new Subject()
        controller.rundeckAppAuthorizer = Mock(AppAuthorizer) {
            applicationType(_, 'user') >> Mock(AuthorizingAppType) {
                isAuthorized(_) >> false
                getAuthContext() >> authContext
            }
        }
        controller.userService = Mock(UserService) {
            validateUserExists('bob') >> true
            findOrCreateUser('bob') >> user
        }
        controller.tokenDataProvider = Mock(TokenDataProvider) {
            countTokensByCreatorAndType('bob', _) >> 0L
            findAllUserTokensByCreator('bob', _) >> []
        }
        controller.configurationService = new ConfigurationServiceStub()
        controller.apiService = Mock(ApiService) {
            1 * isSelfOnlyTokenCreator(authContext) >> selfOnly
            1 * maxTokenDurationConfig(selfOnly) >> cap
            0 * maxTokenDurationConfig()
        }

        when:
        def model = controller.profile()

        then:
        model.tokenMaxExpiration == cap
        model.tokenAdmin == false
        model.user == user

        where:
        selfOnly | cap
        true     | 1296000L
        false    | 2592000L
    }

    /** minimal stand-in so the pagination lookup of max-per-page is satisfied */
    static class ConfigurationServiceStub {
        Integer getInteger(String name, Integer defaultValue) { defaultValue }
    }
}
