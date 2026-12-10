package org.rundeck.app.data.options

import rundeck.services.ConfigurationService
import spock.lang.Specification
import spock.lang.Unroll

/**
 * Tests how {@link RemoteUrlPolicy} reads its settings from the configuration.
 */
class RemoteUrlPolicySpec extends Specification {

    @Unroll
    def "max response bytes #raw parses to #expected"() {
        expect:
        RemoteUrlPolicy.parseMaxResponseBytes(raw) == expected

        where:
        raw           | expected
        null          | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        ''            | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '   '         | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        'abc'         | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '10MB'        | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '1.5'         | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '0'           | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '-5'          | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '99999999999' | RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        '2048'        | 2048L
        ' 4096 '      | 4096L
    }

    def "fromConfiguration falls back to the default for an invalid size"() {
        given:
        def config = Mock(ConfigurationService) {
            getBoolean(RemoteUrlPolicy.PROP_BLOCK_INTERNAL, true) >> true
            getString(RemoteUrlPolicy.PROP_MAX_RESPONSE_BYTES, null) >> raw
        }

        when:
        def policy = RemoteUrlPolicy.fromConfiguration(config)

        then:
        notThrown(NumberFormatException)
        policy.maxResponseBytes == RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES

        where:
        raw << ['', 'not-a-number', '99999999999']
    }

    def "fromConfiguration reads a valid size"() {
        given:
        def config = Mock(ConfigurationService) {
            getBoolean(RemoteUrlPolicy.PROP_BLOCK_INTERNAL, true) >> true
            getString(RemoteUrlPolicy.PROP_MAX_RESPONSE_BYTES, null) >> '2048'
        }

        expect:
        RemoteUrlPolicy.fromConfiguration(config).maxResponseBytes == 2048L
    }

    def "fromConfiguration without configuration uses the defaults"() {
        when:
        def policy = RemoteUrlPolicy.fromConfiguration(null)

        then:
        policy.maxResponseBytes == RemoteUrlPolicy.DEFAULT_MAX_RESPONSE_BYTES
        policy.guard.isBlockingEnabled()
    }
}
