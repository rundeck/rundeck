package org.rundeck.app.data.options

import com.dtolabs.rundeck.core.http.ApacheHttpClient
import com.dtolabs.rundeck.core.http.RemoteUrlGuard
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.rundeck.app.jobs.options.JobOptionConfigRemoteUrl
import org.rundeck.app.jobs.options.RemoteUrlAuthenticationType
import org.rundeck.util.HttpClientCreator
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class RemoteUrlFetcherSpec extends Specification {

    @TempDir
    Path tmp

    MockWebServer server
    MockWebServer other

    def setup() {
        server = new MockWebServer()
        server.start()
        other = new MockWebServer()
        other.start()
    }

    def cleanup() {
        server.shutdown()
        other.shutdown()
    }

    private HttpClientCreator creator() {
        return { -> new ApacheHttpClient() } as HttpClientCreator
    }

    private RemoteUrlPolicy allowLoopback() {
        return new RemoteUrlPolicy(guard: RemoteUrlGuard.fromConfig(true, 'localhost, 127.0.0.0/8'))
    }

    private String urlFor(MockWebServer s, String path = '/opts.json', String host = 'localhost') {
        return "http://${host}:${s.port}${path}"
    }

    private static MockResponse json(String body = '[{"name":"a","value":"1"}]') {
        return new MockResponse().setResponseCode(200).addHeader('Content-Type', 'application/json').setBody(body)
    }

    private Map fetch(String url, RemoteUrlPolicy policy, JobOptionConfigRemoteUrl cfg = null) {
        return RemoteUrlFetcher.fetch(creator(), url, cfg, 5, 1, false, policy)
    }

    def "loopback http is rejected by default and never contacted"() {
        given:
        server.enqueue(json())

        when:
        def result = fetch(urlFor(server), null)

        then:
        result.error == RemoteUrlGuard.HOST_NOT_ALLOWED
        !result.json
        server.requestCount == 0
    }

    @Unroll
    def "internal address #url is rejected by default"() {
        when:
        def result = fetch(url, new RemoteUrlPolicy())

        then:
        result.error == RemoteUrlGuard.HOST_NOT_ALLOWED

        where:
        url << ['http://127.0.0.1:1/x', 'http://[::1]:1/x', 'http://169.254.1.1/x/',
                'http://10.0.0.1/x', 'http://172.16.4.4/x', 'http://192.168.0.10/x', 'http://100.64.1.1/x',
                'http://[fd00::1]/x', 'http://[::ffff:127.0.0.1]/x', 'http://0.0.0.0/x']
    }

    def "allow listed loopback host is fetched"() {
        given:
        server.enqueue(json())

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        !result.error
        result.json.size() == 1
        result.stats.httpStatusCode == 200
        result.stats.contentSHA1
        server.requestCount == 1
    }

    def "blocking can be disabled"() {
        given:
        server.enqueue(json())

        when:
        def result = fetch(urlFor(server), new RemoteUrlPolicy(guard: new RemoteUrlGuard(false, [])))

        then:
        result.json
    }

    def "redirect to an internal address is rejected"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', 'http://169.254.1.1/x/'))
        def policy = new RemoteUrlPolicy(guard: RemoteUrlGuard.fromConfig(true, 'localhost'))

        when:
        def result = fetch(urlFor(server), policy)

        then:
        result.error == RemoteUrlGuard.HOST_NOT_ALLOWED
        server.requestCount == 1
    }

    def "redirect to a non http scheme is rejected"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', 'file:///var/data/other.json'))

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        result.error == RemoteUrlGuard.SCHEME_NOT_ALLOWED
    }

    def "same host redirect is followed and relative locations resolve"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(301).addHeader('Location', '/final.json'))
        server.enqueue(json())

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        result.json
        server.takeRequest().path == '/opts.json'
        server.takeRequest().path == '/final.json'
    }

    def "query only redirect location keeps the path of the current url"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', '?page=2'))
        server.enqueue(json())

        when:
        def result = fetch(urlFor(server, '/dir/opts.json?page=1'), allowLoopback())

        then:
        result.json
        server.takeRequest().path == '/dir/opts.json?page=1'
        server.takeRequest().path == '/dir/opts.json?page=2'
    }

    def "redirects are capped"() {
        given:
        (1..10).each {
            server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', '/loop'))
        }

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        result.error == RemoteUrlFetcher.TOO_MANY_REDIRECTS
        server.requestCount == RemoteUrlPolicy.DEFAULT_MAX_REDIRECTS + 1
    }

    def "url credentials are not forwarded to a different host"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', urlFor(other, '/stolen', '127.0.0.1')))
        other.enqueue(json())

        when:
        def result = fetch("http://admin:s3cret@localhost:${server.port}/opts.json", allowLoopback())

        then:
        result.json
        server.takeRequest().getHeader('Authorization')
        other.takeRequest().getHeader('Authorization') == null
    }

    def "bearer token is not forwarded to a different host but is kept on the same host"() {
        given:
        def cfg = new JobOptionConfigRemoteUrl()
        cfg.authenticationType = RemoteUrlAuthenticationType.BEARER_TOKEN
        cfg.token = 'tok123'
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', '/same'))
        server.enqueue(new MockResponse().setResponseCode(302).addHeader('Location', urlFor(other, '/x', '127.0.0.1')))
        other.enqueue(json())

        when:
        def result = fetch(urlFor(server), allowLoopback(), cfg)

        then:
        result.json
        server.takeRequest().getHeader('Authorization') == 'Bearer tok123'
        server.takeRequest().getHeader('Authorization') == 'Bearer tok123'
        other.takeRequest().getHeader('Authorization') == null
    }

    def "oversized response is rejected"() {
        given:
        server.enqueue(json('[' + ('"x",' * 100) + '"y"]'))
        def policy = allowLoopback()
        policy.maxResponseBytes = 50

        when:
        def result = fetch(urlFor(server), policy)

        then:
        result.error == RemoteUrlFetcher.TOO_LARGE
        !result.json
    }

    def "oversized chunked response without a length is abandoned instead of drained"() {
        given: "a slow chunked body that would take about 20 seconds to read in full"
        server.enqueue(new MockResponse().setResponseCode(200)
                                         .addHeader('Content-Type', 'application/json')
                                         .setChunkedBody('x' * 40000, 1024)
                                         .throttleBody(2048, 1, TimeUnit.SECONDS))
        def policy = allowLoopback()
        policy.maxResponseBytes = 4096

        when:
        long start = System.currentTimeMillis()
        def result = fetch(urlFor(server), policy)
        long elapsed = System.currentTimeMillis() - start

        then:
        result.error == RemoteUrlFetcher.TOO_LARGE
        elapsed < 12000
    }

    def "readLimited aborts instead of closing the stream when the limit is exceeded"() {
        given:
        boolean streamClosed = false
        boolean aborted = false
        def stream = new ByteArrayInputStream(new byte[100]) {
            @Override
            void close() {
                streamClosed = true
            }
        }
        def abort = { aborted = true } as Closeable

        expect:
        RemoteUrlFetcher.readLimited(stream, 10, abort) == null
        aborted
        !streamClosed
    }

    def "readLimited closes the stream when within the limit or when no abort is given"() {
        given:
        boolean streamClosed = false
        def stream = new ByteArrayInputStream('abc'.bytes) {
            @Override
            void close() {
                streamClosed = true
            }
        }

        expect:
        RemoteUrlFetcher.readLimited(stream, 10, { throw new IllegalStateException() } as Closeable) == 'abc'
        streamClosed
        RemoteUrlFetcher.readLimited(new ByteArrayInputStream(new byte[100]), 10) == null
    }

    def "error status returns an error"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(500))

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        result.error.startsWith('Server returned an error response: 500')
    }

    def "unexpected content type is rejected"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(200).addHeader('Content-Type', 'text/html').setBody('[]'))

        when:
        def result = fetch(urlFor(server), allowLoopback())

        then:
        result.error.startsWith('Unexpected content type received')
    }

    def "unsupported protocol throws"() {
        when:
        fetch('ftp://example.com/x', new RemoteUrlPolicy())

        then:
        thrown(Exception)
    }

    def "unsupported protocol error does not leak url credentials"() {
        when:
        fetch('ftp://user:secret@host/x', new RemoteUrlPolicy())

        then:
        def e = thrown(Exception)
        !e.message.contains('secret')
        e.message.contains('user')
    }

    // file: URLs

    def "file urls are disabled by default"() {
        given:
        def f = Files.writeString(tmp.resolve('opts.json'), '[1,2]').toFile()

        when:
        def result = fetch(f.toURI().toString(), new RemoteUrlPolicy())

        then:
        result.error == RemoteUrlFetcher.FILE_DISABLED
        !result.json
    }

    def "file inside the base dir is read"() {
        given:
        def f = Files.writeString(tmp.resolve('opts.json'), '[{"name":"a","value":"1"}]').toFile()
        def policy = new RemoteUrlPolicy(fileBaseDir: tmp.toString())

        when:
        def result = fetch(f.toURI().toString(), policy)

        then:
        !result.error
        result.json.size() == 1
        result.stats.contentLength == f.length()
        result.stats.contentSHA1
    }

    def "file outside the base dir is rejected"() {
        given:
        def base = Files.createDirectory(tmp.resolve('base'))
        def outside = Files.writeString(tmp.resolve('secret.json'), '["secret"]').toFile()
        def policy = new RemoteUrlPolicy(fileBaseDir: base.toString())

        when:
        def result = fetch(outside.toURI().toString(), policy)

        then:
        result.error == RemoteUrlFetcher.FILE_NOT_ALLOWED
        !result.json
    }

    def "dot dot traversal out of the base dir is rejected"() {
        given:
        def base = Files.createDirectory(tmp.resolve('base'))
        Files.writeString(tmp.resolve('secret.json'), '["secret"]')
        def policy = new RemoteUrlPolicy(fileBaseDir: base.toString())

        when:
        def result = fetch("file://${base}/../secret.json", policy)

        then:
        result.error == RemoteUrlFetcher.FILE_NOT_ALLOWED
    }

    def "symlink escaping the base dir is rejected"() {
        given:
        def base = Files.createDirectory(tmp.resolve('base'))
        def secret = Files.writeString(tmp.resolve('secret.json'), '["secret"]')
        def link = Files.createSymbolicLink(base.resolve('link.json'), secret)
        def policy = new RemoteUrlPolicy(fileBaseDir: base.toString())

        when:
        def result = fetch(link.toUri().toString(), policy)

        then:
        result.error == RemoteUrlFetcher.FILE_NOT_ALLOWED
    }

    def "sibling directory sharing the base dir name prefix is rejected"() {
        given:
        def base = Files.createDirectory(tmp.resolve('base'))
        def sibling = Files.createDirectory(tmp.resolve('base-evil'))
        def f = Files.writeString(sibling.resolve('x.json'), '[1]').toFile()
        def policy = new RemoteUrlPolicy(fileBaseDir: base.toString())

        when:
        def result = fetch(f.toURI().toString(), policy)

        then:
        result.error == RemoteUrlFetcher.FILE_NOT_ALLOWED
    }

    def "file url with a remote authority is rejected"() {
        given:
        def policy = new RemoteUrlPolicy(fileBaseDir: tmp.toString())

        when:
        def result = fetch('file://evil.example/share/x.json', policy)

        then:
        result.error
        !result.json
    }

    def "missing file inside the base dir reports an error"() {
        given:
        def policy = new RemoteUrlPolicy(fileBaseDir: tmp.toString())

        when:
        def result = fetch(tmp.resolve('nope.json').toUri().toString(), policy)

        then:
        result.error
    }

    def "file url that cannot be canonicalized returns a generic error without internal paths"() {
        given:
        def policy = new RemoteUrlPolicy(fileBaseDir: tmp.toString())

        when: "a NUL byte makes the path invalid, so canonicalization throws IOException"
        def result = fetch("file://${tmp}/bad%00name.json", policy)

        then:
        result.error == 'Invalid file URL.'
        !result.error.contains(tmp.toString())
        !result.json
    }
}
