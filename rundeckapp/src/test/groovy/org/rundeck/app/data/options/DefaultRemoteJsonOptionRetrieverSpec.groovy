package org.rundeck.app.data.options

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import rundeck.services.ConfigurationService
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class DefaultRemoteJsonOptionRetrieverSpec extends Specification {

    @TempDir
    Path tmp

    MockWebServer server

    def setup() {
        server = new MockWebServer()
        server.start()
    }

    def cleanup() {
        server.shutdown()
    }

    private ConfigurationService config(Map<String, Object> values) {
        return Mock(ConfigurationService) {
            getBoolean(RemoteUrlPolicy.PROP_BLOCK_INTERNAL, true) >> values.getOrDefault('block', true)
            getString(RemoteUrlPolicy.PROP_ALLOWED_HOSTS, null) >> values.allowed
            getString(RemoteUrlPolicy.PROP_FILE_BASE_DIR, null) >> values.baseDir
            getString(RemoteUrlPolicy.PROP_MAX_RESPONSE_BYTES, null) >> values.maxBytes
        }
    }

    def "loopback url is blocked with default configuration"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(200).addHeader('Content-Type', 'application/json').setBody('[]'))
        def retriever = new DefaultRemoteJsonOptionRetriever(configurationService: config([:]))

        when:
        def response = retriever.getRemoteJson("http://localhost:${server.port}/o.json", 5, 0, 1, false)

        then:
        response.error
        response.json == null
        server.requestCount == 0
    }

    def "retriever works without configuration and still blocks internal hosts"() {
        when:
        def response = new DefaultRemoteJsonOptionRetriever().getRemoteJson('http://169.254.1.1/x', 5, 0, 1, false)

        then:
        response.error
    }

    def "allow listed host is fetched and stats are populated"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(200).addHeader('Content-Type', 'application/json')
                                         .setBody('[{"name":"a","value":"1","selected":true}]'))
        def retriever = new DefaultRemoteJsonOptionRetriever(configurationService: config([allowed: 'localhost']))

        when:
        def response = retriever.getRemoteJson("http://localhost:${server.port}/o.json", 5, 0, 1, false)

        then:
        !response.error
        response.json[0].selected == true
        response.stats.httpStatusCode == 200
        response.stats.url.contains('/o.json')
        response.stats.contentSHA1
        response.stats.durationTime >= 0
    }

    def "redirect to internal address is blocked"() {
        given:
        server.enqueue(new MockResponse().setResponseCode(307).addHeader('Location', 'http://127.0.0.1:1/x'))
        def retriever = new DefaultRemoteJsonOptionRetriever(configurationService: config([allowed: 'localhost']))

        when:
        def response = retriever.getRemoteJson("http://localhost:${server.port}/o.json", 5, 0, 1, false)

        then:
        response.error
        response.json == null
    }

    def "file urls are disabled unless a base dir is configured"() {
        given:
        def f = Files.writeString(tmp.resolve('o.json'), '[1]').toFile()

        when:
        def disabled = new DefaultRemoteJsonOptionRetriever(configurationService: config([:]))
                .getRemoteJson(f.toURI().toString(), 5, 0, 1, false)
        def enabled = new DefaultRemoteJsonOptionRetriever(configurationService: config([baseDir: tmp.toString()]))
                .getRemoteJson(f.toURI().toString(), 5, 0, 1, false)

        then:
        disabled.error == RemoteUrlFetcher.FILE_DISABLED
        !enabled.error
        enabled.json.size() == 1
    }

    def "file outside the base dir is rejected"() {
        given:
        def base = Files.createDirectory(tmp.resolve('base'))
        def outside = Files.writeString(tmp.resolve('secret.json'), '[1]').toFile()

        when:
        def response = new DefaultRemoteJsonOptionRetriever(configurationService: config([baseDir: base.toString()]))
                .getRemoteJson(outside.toURI().toString(), 5, 0, 1, false)

        then:
        response.error == RemoteUrlFetcher.FILE_NOT_ALLOWED
    }
}
