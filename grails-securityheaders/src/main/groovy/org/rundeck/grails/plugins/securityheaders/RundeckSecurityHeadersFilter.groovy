/*
 * Copyright 2019 Rundeck, Inc. (http://rundeck.com)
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

package org.rundeck.grails.plugins.securityheaders

import grails.config.Config
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextAware
import org.springframework.web.filter.GenericFilterBean
import org.springframework.web.filter.OncePerRequestFilter

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletException
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

class RundeckSecurityHeadersFilter extends OncePerRequestFilter implements ApplicationContextAware {
    private static final transient Logger LOG = LoggerFactory.getLogger(RundeckSecurityHeadersFilter.class);

    def Map config

    ApplicationContext applicationContext
    boolean enabled

    /**
     * The live application config. When set, {@link #enabled} and {@link #config} are read from it on the first
     * request instead of being fixed at bean definition, because doWithSpring runs before
     * rundeck-config.properties is merged and would drop an operator's header settings.
     */
    Config applicationConfig
    private volatile boolean resolved

    /**
     * Reads the header settings from {@link #applicationConfig} once, if one was given.
     */
    void resolveConfig() {
        if (resolved || applicationConfig == null) {
            return
        }
        synchronized (this) {
            if (!resolved) {
                enabled = applicationConfig.getProperty('rundeck.security.httpHeaders.enabled', Boolean, false)
                config = applicationConfig.getProperty('rundeck.security.httpHeaders.provider', HashMap, [:])
                resolved = true
            }
        }
    }

    @Override
    void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain)
            throws IOException, ServletException {

        resolveConfig()
        if (enabled) {
            def securityHeaders = applicationContext.getBeansOfType(SecurityHeaderProvider)
            for (SecurityHeaderProvider provider : securityHeaders.values()) {
                def provSettings = config.get(provider.name)
                def confEnabled = provSettings?.get('enabled')
                if (confEnabled == null) {
                    confEnabled = provider.defaultEnabled
                } else {
                    confEnabled = confEnabled in ['true', true]
                }
                if (confEnabled) {
                    Map provConf = provSettings?.get('config') ?: [:]
                    def list = provider.getSecurityHeaders(request, response, provConf)
                    if (list) {
                        list.each { SecurityHeader header ->
                            response.addHeader(header.name, header.value)
                        }
                    }
                }
            }
        }
        chain.doFilter(request, response);
    }
}
