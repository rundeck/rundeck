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

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.security.web.authentication.preauth.AbstractPreAuthenticatedProcessingFilter

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletException
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest


class RundeckPreauthenticationRequestHeaderFilter extends AbstractPreAuthenticatedProcessingFilter {
    private static final transient Logger LOG = LoggerFactory.getLogger(RundeckPreauthenticationRequestHeaderFilter.class);

    boolean enabled;
    String rolesAttribute = "REMOTE_USER_GROUPS";
    String userNameHeader = null
    String rolesHeader = null
    /**
     * Property key (read lazily from the Spring environment) holding the comma separated IPs / CIDR ranges of
     * the proxies allowed to supply the preauthenticated user and roles headers.
     */
    static final String TRUSTED_PROXIES_KEY = "rundeck.security.authorization.preauthenticated.trustedProxies"
    /** Live environment, read on first use because rundeck-config.properties is not merged at bean definition time. */
    Environment environment

    private volatile boolean trustedProxiesResolved = false
    private TrustedProxyMatcher trustedProxies

    @Override
    void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        if(!enabled) {
            chain.doFilter(request,response)
        } else if(!isPeerTrusted((HttpServletRequest)request)) {
            //fall through unauthenticated: the headers are not honoured
            chain.doFilter(request,response)
        } else {
            addForwardedRolesToRequestAttribute((HttpServletRequest)request)
            super.doFilter(request, response, chain)
        }
    }

    /**
     * Decides whether the request's TCP peer (request.remoteAddr, never X-Forwarded-For) may supply the
     * preauth headers. With no list configured every peer is trusted (historic behaviour) and one WARN is
     * logged the first time; with a list configured only a peer inside it is trusted.
     */
    private boolean isPeerTrusted(HttpServletRequest request) {
        TrustedProxyMatcher matcher = resolveTrustedProxies()
        if (matcher == null) {
            return true
        }
        String peer = request.remoteAddr
        boolean trusted = matcher.matches(peer)
        if (!trusted) {
            LOG.warn("Ignoring preauthenticated headers from untrusted peer address ${peer}: not in ${TRUSTED_PROXIES_KEY}")
        }
        return trusted
    }

    private TrustedProxyMatcher resolveTrustedProxies() {
        if (!trustedProxiesResolved) {
            synchronized (this) {
                if (!trustedProxiesResolved) {
                    String spec = environment?.getProperty(TRUSTED_PROXIES_KEY)
                    if (spec?.trim()) {
                        trustedProxies = new TrustedProxyMatcher(spec)
                        LOG.info("Preauthenticated login restricted to ${trustedProxies.size()} trusted proxy entries (${TRUSTED_PROXIES_KEY})")
                    } else {
                        LOG.warn("Preauthenticated login is enabled but ${TRUSTED_PROXIES_KEY} is not set: " +
                                 "any client that can reach Rundeck directly can forge the user and roles headers. " +
                                 "Set it to the IPs/CIDR ranges of your reverse proxy, and/or restrict network access.")
                    }
                    trustedProxiesResolved = true
                }
            }
        }
        return trustedProxies
    }

    @Override
    protected Object getPreAuthenticatedPrincipal(final HttpServletRequest request) {
        String forwardedUser = request.remoteUser  //in AJP this will be set by apache
        if(userNameHeader != null) {
            forwardedUser = request.getHeader(userNameHeader)
            LOG.debug("User header " + userNameHeader);
            LOG.debug("User / UUID received " + forwardedUser);
        }
        return forwardedUser
    }

    @Override
    protected Object getPreAuthenticatedCredentials(final HttpServletRequest request) {
        return addForwardedRolesToRequestAttribute(request)
    }

    private Object addForwardedRolesToRequestAttribute(final HttpServletRequest request) {
        String forwardedRoles = request.getAttribute(rolesAttribute)
        if (rolesAttribute != null && rolesHeader != null) {
            // Get the roles sent by the proxy and add them onto the request as an attribute for
            // PreauthenticatedAttributeRoleSource
            forwardedRoles = request.getHeader(rolesHeader);
            request.setAttribute(rolesAttribute, forwardedRoles);
            LOG.debug("Roles header " + rolesHeader);
            LOG.debug("Roles received " + forwardedRoles);
        }
        return forwardedRoles
    }
}
