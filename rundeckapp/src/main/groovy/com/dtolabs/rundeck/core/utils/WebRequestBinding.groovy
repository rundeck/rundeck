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

import groovy.transform.CompileStatic
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.context.request.RequestContextHolder

/**
 * Helpers for work that runs on a background thread and must not depend on a web request.
 *
 * The async task decorator binds the request that submitted a task onto the worker. That request
 * belongs to a response that was usually answered long before the work finishes, and Jetty 12
 * recycles it once the response completes. The decorator can only check that the request is alive
 * when the task starts; it cannot stop the container from recycling it while the task runs. Any
 * code that then reads the bound request -- for example the link generator building a server URL --
 * throws a NullPointerException from inside the container's request object.
 *
 * Work that has no use for the request is better off not holding it at all, so that nothing can
 * read it after it dies.
 */
@CompileStatic
class WebRequestBinding {

    private WebRequestBinding() {
    }

    /**
     * Runs the closure with no web request bound to the current thread, then restores whatever was
     * bound before. Without a bound request, code that would otherwise read it falls back to its
     * configured defaults (the link generator answers with the configured server URL).
     *
     * @param work the work to run
     * @return the closure's result
     */
    static <T> T withoutBoundRequest(Closure<T> work) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes()
        RequestContextHolder.resetRequestAttributes()
        try {
            return work.call()
        } finally {
            if (bound != null) {
                RequestContextHolder.setRequestAttributes(bound)
            }
        }
    }
}
