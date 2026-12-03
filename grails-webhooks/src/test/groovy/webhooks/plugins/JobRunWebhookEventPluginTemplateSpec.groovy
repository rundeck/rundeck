package webhooks.plugins

import com.dtolabs.rundeck.core.webhook.WebhookEventException
import spock.lang.Specification
import spock.lang.Unroll
import webhooks.template.WebhookTemplateCache

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Tests template rendering in {@link JobRunWebhookEventPlugin}, cached and uncached.
 */
class JobRunWebhookEventPluginTemplateSpec extends Specification {

    def setup() {
        WebhookTemplateCache.clear()
        System.clearProperty(WebhookTemplateCache.SYSTEM_PROPERTY)
    }

    def cleanup() {
        WebhookTemplateCache.clear()
        System.clearProperty(WebhookTemplateCache.SYSTEM_PROPERTY)
    }

    @Unroll
    def "cached output matches uncached for #input"() {
        given:
        def data = [data: [x: 'val', y: 'a "q" & <b>'], webhook: [id: 'w1']]

        expect:
        JobRunWebhookEventPlugin.groovyTemplate(input, data, true) == JobRunWebhookEventPlugin.groovyTemplate(input, data, false)

        where:
        input << [
            '${data.x}',
            '-opt ${data.x} -other ${data.y}',
            '${data.missing}',
            '${webhook.id}-${data.x}',
            'literal text',
            '<%= data.x %>',
        ]
    }

    def "empty input returns empty string"() {
        expect:
        JobRunWebhookEventPlugin.groovyTemplate(input, [:], cached) == ''

        where:
        input | cached
        null  | true
        ''    | true
        null  | false
        ''    | false
    }

    def "literal input is returned without compiling when cached"() {
        when:
        def result = JobRunWebhookEventPlugin.groovyTemplate('just text', [:], true)

        then:
        result == 'just text'
        WebhookTemplateCache.size() == 0
    }

    def "same template compiles once across events when cached"() {
        given:
        def data = [data: [x: 'v']]

        when:
        def results = (1..50).collect { JobRunWebhookEventPlugin.groovyTemplate('${data.x}', data, true) }

        then:
        results.every { it == 'v' }
        WebhookTemplateCache.size() == 1
    }

    def "uncached path does not populate the cache"() {
        when:
        JobRunWebhookEventPlugin.groovyTemplate('${data.x}', [data: [x: 'v']], false)

        then:
        WebhookTemplateCache.size() == 0
    }

    @Unroll
    def "compile error maps to DataSubstitutionError with the same message, cached=#cached"() {
        when:
        JobRunWebhookEventPlugin.groovyTemplate('${data.x', [data: [x: 'v']], cached)

        then:
        WebhookEventException e = thrown()
        e.message == 'Failed to substitute data'
        e.failureReason == JobRunWebhookEventPlugin.WebhookJobRunHandlerFailureReason.DataSubstitutionError

        where:
        cached << [true, false]
    }

    def "compile failure is cached and not recompiled"() {
        given:
        def first = WebhookTemplateCache.compile('${data.x')

        when:
        def second = WebhookTemplateCache.compile('${data.x')

        then:
        first.error != null
        second.is(first)
        WebhookTemplateCache.size() == 1
    }

    @Unroll
    def "render error on null nested property throws the same exception as before, cached=#cached"() {
        when:
        JobRunWebhookEventPlugin.groovyTemplate('${data.a.b.c}', [data: [:]], cached)

        then:
        thrown(NullPointerException)

        where:
        cached << [true, false]
    }

    def "concurrent events with the same template compile it once"() {
        given:
        int threads = 200
        ExecutorService pool = Executors.newFixedThreadPool(threads)
        CountDownLatch start = new CountDownLatch(1)
        List<Callable<String>> tasks = (1..threads).collect { int i ->
            new RenderTask(start, "v$i".toString())
        } as List<Callable<String>>

        when:
        List<Future<String>> futures = tasks.collect { Callable<String> task -> pool.submit(task) }
        start.countDown()
        List<String> results = futures.collect { Future<String> f -> f.get(30, TimeUnit.SECONDS) }

        then:
        results.toSet() == (1..threads).collect { "v$it-concurrent".toString() }.toSet()
        WebhookTemplateCache.size() == 1

        cleanup:
        pool.shutdownNow()
    }

    @Unroll
    def "isEnabled feature=#feature prop=#prop is #expected"() {
        given:
        if (prop != null) {
            System.setProperty(WebhookTemplateCache.SYSTEM_PROPERTY, prop)
        }

        expect:
        WebhookTemplateCache.isEnabled(feature) == expected

        where:
        feature | prop    | expected
        true    | null    | true
        false   | null    | false
        true    | 'false' | false
        false   | 'true'  | true
    }

    /**
     * Waits on a latch, then renders the shared template with its own value.
     */
    static class RenderTask implements Callable<String> {
        final CountDownLatch start
        final String value

        RenderTask(CountDownLatch start, String value) {
            this.start = start
            this.value = value
        }

        @Override
        String call() throws Exception {
            start.await()
            return JobRunWebhookEventPlugin.groovyTemplate('${data.x}-concurrent', [data: [x: value]], true)
        }
    }
}
