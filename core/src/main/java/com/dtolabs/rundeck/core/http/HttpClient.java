/*
 * Copyright 2021 Rundeck, Inc. (http://rundeck.com)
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
package com.dtolabs.rundeck.core.http;

import java.net.URI;

public interface HttpClient<R> {

    HttpClient<R> setUri(URI uri);
    HttpClient<R> setFollowRedirects(boolean redirects);
    HttpClient<R> setBasicAuthCredentials(String username, String password);
    HttpClient<R> setTimeout(int timeoutMs);
    HttpClient<R> setMethod(Method method);
    HttpClient<R> setRetryCount(int count);
    HttpClient<R> addHeader(String name, String value);
    HttpClient<R> addPayload(String contentType, String payload);
    void execute(RequestProcessor<R> processor) throws Exception;

    /**
     * Installs a resolver that decides which addresses the client may connect to. The addresses it
     * returns are the ones used to open the connection, so the destination is validated at connect
     * time and cannot change between validation and use. The default
     * implementation fails closed: it cannot enforce a resolver, so it rejects one that has blocking
     * enabled rather than silently ignoring it. Passing null or a non-blocking resolver is a no-op.
     * Clients that can enforce the resolver override this method.
     *
     * @param resolver destination resolver, or null to use the system resolver
     * @return this client
     * @throws UnsupportedOperationException when the resolver has blocking enabled and this client
     *                                       cannot enforce it
     */
    default HttpClient<R> setDestinationResolver(DestinationResolver resolver) {
        if (resolver != null && resolver.isBlockingEnabled()) {
            throw new UnsupportedOperationException(
                getClass().getName() + " cannot enforce a blocking destination resolver"
            );
        }
        return this;
    }

    enum Method {
        GET,POST,PUT,DELETE,HEAD,OPTIONS
    }
}
