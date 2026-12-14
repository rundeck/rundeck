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
package com.dtolabs.rundeck.core.http

import spock.lang.Specification

/**
 * Verifies the fail-closed default of {@link HttpClient#setDestinationResolver}.
 */
class HttpClientDefaultsSpec extends Specification {

    /** Minimal client that does not override setDestinationResolver. */
    static class PlainClient implements HttpClient<Object> {
        HttpClient<Object> setUri(URI uri) { this }
        HttpClient<Object> setFollowRedirects(boolean redirects) { this }
        HttpClient<Object> setBasicAuthCredentials(String username, String password) { this }
        HttpClient<Object> setTimeout(int timeoutMs) { this }
        HttpClient<Object> setMethod(HttpClient.Method method) { this }
        HttpClient<Object> setRetryCount(int count) { this }
        HttpClient<Object> addHeader(String name, String value) { this }
        HttpClient<Object> addPayload(String contentType, String payload) { this }
        void execute(RequestProcessor<Object> processor) throws Exception {}
    }

    def "default rejects a blocking resolver"() {
        when:
        new PlainClient().setDestinationResolver(new RemoteUrlGuard(true, []))

        then:
        thrown(UnsupportedOperationException)
    }

    def "default accepts null or a non blocking resolver"() {
        given:
        def client = new PlainClient()

        expect:
        client.setDestinationResolver(null).is(client)
        client.setDestinationResolver(new RemoteUrlGuard(false, [])).is(client)
    }
}
