/*
 * Copyright 2018 Rundeck, Inc. (http://rundeck.com)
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
package org.rundeck.security

import spock.lang.Specification

import jakarta.servlet.http.HttpServletRequest


class RundeckPreauthenticationRequestHeaderFilterTest extends Specification {
    def "GetPreAuthenticatedPrincipal when provided by AJP"() {
        when:
        def request = Stub(HttpServletRequest) {
            getRemoteUser() >> "userByAjp"
        }

        RundeckPreauthenticationRequestHeaderFilter filter = new RundeckPreauthenticationRequestHeaderFilter()
        def result = filter.getPreAuthenticatedPrincipal(request)

        then:
        result == "userByAjp"
    }

    def "GetPreAuthenticatedCredentials when provided by AJP"() {
        when:
        def request = Stub(HttpServletRequest) {
            getAttribute("REMOTE_USER_GROUPS") >> "admin:user:group1"
        }

        RundeckPreauthenticationRequestHeaderFilter filter = new RundeckPreauthenticationRequestHeaderFilter()
        def result = filter.getPreAuthenticatedCredentials(request)

        then:
        result == "admin:user:group1"
    }

    def "GetPreAuthenticatedPrincipal from header"() {
        when:
        String usernameHeader = "username"
        def request = Stub(HttpServletRequest) {
            getHeader(usernameHeader) >> "the_user"
        }

        RundeckPreauthenticationRequestHeaderFilter filter = new RundeckPreauthenticationRequestHeaderFilter()
        filter.userNameHeader = usernameHeader
        def result = filter.getPreAuthenticatedPrincipal(request)

        then:
        result == "the_user"
    }

    def "GetPreAuthenticatedCredentials from header"() {
        when:
        def request = Stub(HttpServletRequest) {
            getHeader("roles") >> "admin:role1"
        }

        RundeckPreauthenticationRequestHeaderFilter filter = new RundeckPreauthenticationRequestHeaderFilter()
        filter.rolesHeader = "roles"
        def result = filter.getPreAuthenticatedCredentials(request)

        then:
        result == "admin:role1"
    }

    private RundeckPreauthenticationRequestHeaderFilter filterWith(String trustedProxies) {
        def env = new org.springframework.mock.env.MockEnvironment()
        if (trustedProxies != null) {
            env.setProperty(RundeckPreauthenticationRequestHeaderFilter.TRUSTED_PROXIES_KEY, trustedProxies)
        }
        def filter = new RundeckPreauthenticationRequestHeaderFilter()
        filter.enabled = true
        filter.userNameHeader = 'X-Forwarded-Uuid'
        filter.rolesHeader = 'X-Forwarded-Roles'
        filter.environment = env
        // the preauth path reaches the manager; reject so no real authentication happens
        filter.authenticationManager = Stub(org.springframework.security.authentication.AuthenticationManager) {
            authenticate(_) >> { throw new org.springframework.security.authentication.BadCredentialsException('test') }
        }
        filter
    }

    private org.springframework.mock.web.MockHttpServletRequest forgedRequest(String peer) {
        def request = new org.springframework.mock.web.MockHttpServletRequest()
        request.remoteAddr = peer
        request.addHeader('X-Forwarded-Uuid', 'forger')
        request.addHeader('X-Forwarded-Roles', 'admin')
        request.addHeader('X-Forwarded-For', '10.0.0.1') // must never influence the decision
        request
    }

    private void run(RundeckPreauthenticationRequestHeaderFilter filter, request) {
        filter.doFilter(request,
                        new org.springframework.mock.web.MockHttpServletResponse(),
                        new org.springframework.mock.web.MockFilterChain())
    }

    def "list not configured: headers are honoured from any peer (unchanged behaviour)"() {
        given:
        def filter = filterWith(null)
        def request = forgedRequest('203.0.113.9')

        when:
        run(filter, request)

        then: 'the preauth path ran: roles attribute populated'
        request.getAttribute(filter.rolesAttribute) == 'admin'
    }

    def "list configured and peer outside it: headers not honoured, request continues"() {
        given:
        def filter = filterWith('10.0.0.0/8, 127.0.0.1')
        def request = forgedRequest('203.0.113.9')
        def chain = new org.springframework.mock.web.MockFilterChain()

        when:
        filter.doFilter(request, new org.springframework.mock.web.MockHttpServletResponse(), chain)

        then:
        request.getAttribute(filter.rolesAttribute) == null
        chain.request != null
    }

    def "list configured and peer inside it: preauth path runs"() {
        given:
        def filter = filterWith('10.0.0.0/8, 127.0.0.1')
        def request = forgedRequest('10.4.4.4')

        when:
        run(filter, request)

        then:
        request.getAttribute(filter.rolesAttribute) == 'admin'
    }

    def "list with only malformed entries fails closed"() {
        given:
        def filter = filterWith('proxy.example.com')
        def request = forgedRequest('127.0.0.1')

        when:
        run(filter, request)

        then:
        request.getAttribute(filter.rolesAttribute) == null
    }

    def "filter disabled: untouched whatever the list"() {
        given:
        def filter = filterWith('10.0.0.0/8')
        filter.enabled = false
        def request = forgedRequest('10.0.0.1')

        when:
        run(filter, request)

        then:
        request.getAttribute(filter.rolesAttribute) == null
    }
}
