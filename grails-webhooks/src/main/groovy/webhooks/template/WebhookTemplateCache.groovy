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
package webhooks.template

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import com.google.common.util.concurrent.ExecutionError
import com.google.common.util.concurrent.UncheckedExecutionException
import groovy.text.SimpleTemplateEngine
import groovy.text.Template
import groovy.transform.CompileStatic

import java.util.concurrent.ExecutionException

/**
 * Process-wide cache of compiled Groovy {@link Template}s for webhook plugins.
 *
 * <p>Every {@link SimpleTemplateEngine#createTemplate(String)} call compiles a new class, and compilations
 * serialize on a class-loading lock. Under a webhook burst this blocks the Jetty threads. This cache compiles
 * each distinct template text once and reuses it.</p>
 *
 * <ul>
 *     <li>Keyed by the exact template text, so output matches the uncached path.</li>
 *     <li>Bounded size. Each entry is compiled with its own engine, so an evicted template's class loader
 *     can be collected.</li>
 *     <li>Templates that fail to compile are cached too, so a bad template does not recompile on every event.</li>
 *     <li>Concurrent misses on the same key compile only once.</li>
 * </ul>
 *
 * <p>A compiled {@link Template} is safe to share: each {@link Template#make(Map)} call returns a new
 * {@link Writable}.</p>
 */
@CompileStatic
class WebhookTemplateCache {
    /** Maximum number of distinct templates kept. */
    static final long MAX_SIZE = 1000L

    /** JVM system property that overrides the feature flag. */
    static final String SYSTEM_PROPERTY = 'rundeck.webhook.templateCache.enabled'

    private static final Cache<String, Compiled> CACHE = CacheBuilder.newBuilder()
            .maximumSize(MAX_SIZE)
            .build()

    /**
     * Result of compiling one template: either a template or the compile error.
     */
    @CompileStatic
    static final class Compiled {
        final Template template
        final GroovyRuntimeException error

        Compiled(Template template, GroovyRuntimeException error) {
            this.template = template
            this.error = error
        }
    }

    /**
     * Whether a template needs compilation at all.
     *
     * @param input template text
     * @return false when the text has no {@code $} or {@code <%} markers, so it renders to itself
     */
    static boolean needsCompilation(String input) {
        return input != null && (input.contains('$') || input.contains('<%'))
    }

    /**
     * Resolves whether the cache is enabled. The JVM system property wins when set.
     *
     * @param featureEnabled value of {@code rundeck.feature.webhookTemplateCache.enabled}
     * @return true when cached rendering should be used
     */
    static boolean isEnabled(boolean featureEnabled) {
        String override = System.getProperty(SYSTEM_PROPERTY)
        if (override != null && !override.trim().isEmpty()) {
            return Boolean.parseBoolean(override.trim())
        }
        return featureEnabled
    }

    /**
     * Renders a template with the cached compiled version, compiling it on first use.
     *
     * @param input template text
     * @param data binding
     * @return rendered text
     * @throws GroovyRuntimeException when the template fails to compile or render
     */
    static String renderCached(String input, Map data) throws GroovyRuntimeException {
        Compiled compiled = compile(input)
        if (compiled.error != null) {
            throw compiled.error
        }
        return compiled.template.make(data).toString()
    }

    /**
     * Gets or compiles the template for the given text.
     *
     * @param input template text
     * @return compiled result, possibly holding a cached compile error
     */
    static Compiled compile(String input) {
        try {
            return CACHE.get(input, { -> doCompile(input) })
        } catch (ExecutionException | UncheckedExecutionException | ExecutionError e) {
            Throwable cause = e.cause ?: e
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause
            }
            if (cause instanceof Error) {
                throw (Error) cause
            }
            throw new GroovyRuntimeException(cause)
        }
    }

    /**
     * Compiles one template with a fresh engine. Visible for tests.
     *
     * @param input template text
     * @return compiled result
     */
    static Compiled doCompile(String input) {
        try {
            return new Compiled(new SimpleTemplateEngine().createTemplate(input), null)
        } catch (GroovyRuntimeException ex) {
            return new Compiled(null, ex)
        }
    }

    /**
     * Number of entries in the cache.
     *
     * @return cache size
     */
    static long size() {
        return CACHE.size()
    }

    /**
     * Clears the cache. For tests.
     */
    static void clear() {
        CACHE.invalidateAll()
    }
}
