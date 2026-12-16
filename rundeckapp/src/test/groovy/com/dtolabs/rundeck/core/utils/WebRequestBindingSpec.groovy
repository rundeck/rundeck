/*
 * Copyright 2026 Rundeck, Inc. (http://rundeck.com)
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
package com.dtolabs.rundeck.core.utils

import grails.web.mapping.LinkGenerator
import grails.web.mapping.UrlCreator
import grails.web.mapping.UrlMappingsHolder
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import org.grails.web.mapping.DefaultLinkGenerator
import org.grails.web.servlet.mvc.GrailsWebRequest
import org.grails.web.util.WebUtils
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.web.context.request.RequestContextHolder
import spock.lang.Specification

/**
 * Covers running background work without the web request that submitted it: the request is
 * answered long before a project deletion finishes, and Jetty 12 recycles it meanwhile.
 */
class WebRequestBindingSpec extends Specification {

    /** Stands in for Jetty 12's ServletApiRequest once the container has recycled it. */
    static class RecyclableRequest extends HttpServletRequestWrapper {
        boolean recycled = false

        RecyclableRequest(HttpServletRequest delegate) { super(delegate) }

        @Override
        Object getAttribute(String name) {
            if (recycled) {
                throw new NullPointerException(
                        'Cannot invoke "org.eclipse.jetty.server.Request.getAttribute(String)" because ' +
                        'the return value of "...ServletApiRequest.getRequest()" is null')
            }
            super.getAttribute(name)
        }
    }

    private RecyclableRequest raw

    def setup() {
        raw = new RecyclableRequest(new MockHttpServletRequest())
        WebUtils.storeGrailsWebRequest(
                new GrailsWebRequest(raw, new MockHttpServletResponse(), new MockServletContext()))
    }

    def cleanup() {
        RequestContextHolder.resetRequestAttributes()
    }

    def "no request is bound while the work runs"() {
        when:
            def seen = WebRequestBinding.withoutBoundRequest { RequestContextHolder.getRequestAttributes() }

        then:
            seen == null
    }

    def "the result of the work is returned"() {
        expect:
            WebRequestBinding.withoutBoundRequest { 'done' } == 'done'
    }

    def "the previously bound request is restored afterwards"() {
        given:
            def bound = RequestContextHolder.getRequestAttributes()

        when:
            WebRequestBinding.withoutBoundRequest { 'ignored' }

        then:
            RequestContextHolder.getRequestAttributes().is(bound)
    }

    def "the previously bound request is restored when the work throws"() {
        given:
            def bound = RequestContextHolder.getRequestAttributes()

        when:
            WebRequestBinding.withoutBoundRequest { throw new IllegalStateException('boom') }

        then:
            thrown(IllegalStateException)
            RequestContextHolder.getRequestAttributes().is(bound)
    }

    def "nothing is bound afterwards when nothing was bound before"() {
        given:
            RequestContextHolder.resetRequestAttributes()

        when:
            WebRequestBinding.withoutBoundRequest { 'ignored' }

        then:
            RequestContextHolder.getRequestAttributes() == null
    }

    def "the stock link generator survives a recycled request only when it is not bound"() {
        given: "the generator Grails registers by default, which knows nothing about recycled requests"
            UrlCreator creator = Stub(UrlCreator) {
                createRelativeURL(*_) >> '/menu/index'
                createURL(*_) >> 'http://rundeck.example:4440/menu/index'
            }
            DefaultLinkGenerator generator = new DefaultLinkGenerator('http://rundeck.example:4440')
            generator.setUrlMappingsHolder(Stub(UrlMappingsHolder) {
                getReverseMappingNoDefault(*_) >> creator
                getReverseMapping(*_) >> creator
            })

        when: "the container recycles the request that is still bound to this thread"
            raw.recycled = true
            generator.link(controller: 'menu', action: 'index', absolute: true)

        then: "reading the bound request takes the caller down, which is what aborted the deletion"
            def e = thrown(NullPointerException)
            e.message.contains('getRequest()')

        when: "the same call is made with the request unbound"
            String url = WebRequestBinding.withoutBoundRequest {
                generator.link(controller: 'menu', action: 'index', absolute: true)
            }

        then: "it falls back to the configured server url"
            noExceptionThrown()
            url.startsWith('http://rundeck.example:4440')
    }
}
