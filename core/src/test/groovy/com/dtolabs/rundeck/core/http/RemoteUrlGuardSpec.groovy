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
import spock.lang.Unroll

class RemoteUrlGuardSpec extends Specification {

    @Unroll
    def "address #literal is blocked=#blocked"() {
        expect:
        RemoteUrlGuard.isBlocked(InetAddress.getByName(literal)) == blocked

        where:
        literal                  | blocked
        '127.0.0.1'              | true
        '127.5.5.5'              | true
        '::1'                    | true
        '0.0.0.0'                | true
        '0.1.2.3'                | true
        '169.254.1.1'              | true
        'fe80::1'                | true
        '10.0.0.1'               | true
        '172.16.0.1'             | true
        '172.31.255.255'         | true
        '192.168.1.1'            | true
        '100.64.0.1'             | true
        '100.127.255.255'        | true
        'fc00::1'                | true
        'fd12:3456::1'           | true
        '224.0.0.1'              | true
        'ff02::1'                | true
        '::ffff:127.0.0.1'       | true
        '::ffff:10.1.2.3'        | true
        '::ffff:169.254.1.1'       | true
        '::10.0.0.1'             | true
        '64:ff9b::a00:1'         | true
        '192.0.0.1'              | true
        '192.0.0.255'            | true
        '192.0.2.1'              | true
        '198.18.0.1'             | true
        '198.19.255.255'         | true
        '198.51.100.7'           | true
        '203.0.113.9'            | true
        '240.0.0.1'              | true
        '255.255.255.255'        | true
        '2002:7f00:1::'          | true
        '2002:a00:1::1'          | true
        '2002:c0a8:101::'        | true
        '2001::1'                | true
        '2001:0:4136:e378:8000:63bf:3fff:fdd2' | true
        '2001:db8::1'            | true
        '100::1'                 | true
        '64:ff9b:1::1'           | true
        '2001:0:1::1'            | true
        '100::1:0:0:0'           | true
        '2606:4700:4700::1111'   | false
        '192.0.1.1'              | false
        '198.17.255.255'         | false
        '198.20.0.1'             | false
        '198.51.101.1'           | false
        '203.0.114.1'            | false
        '223.255.255.255'        | false
        '2002:808:808::1'        | false
        '2001:1::1'              | false
        '2001:4860::1'           | false
        '100:0:0:1::1'           | false
        '64:ff9b:2::1'           | false
        '172.32.0.1'             | false
        '172.15.0.1'             | false
        '100.63.255.255'         | false
        '100.128.0.1'            | false
        '8.8.8.8'                | false
        '93.184.216.34'          | false
        '2001:4860:4860::8888'   | false
        '::ffff:8.8.8.8'         | false
    }

    def "resolve rejects localhost when blocking is on"() {
        given:
        def guard = new RemoteUrlGuard(true, [])

        when:
        guard.resolve('localhost')

        then:
        def e = thrown(DestinationNotAllowedException)
        e.message == RemoteUrlGuard.HOST_NOT_ALLOWED
        !e.message.contains('127.0.0.1')
    }

    def "resolve rejects IP literals in brackets and plain form"() {
        given:
        def guard = new RemoteUrlGuard(true, [])

        when:
        guard.resolve(host)

        then:
        thrown(DestinationNotAllowedException)

        where:
        host << ['127.0.0.1', '[::1]', '169.254.1.1', '10.0.0.5']
    }

    def "resolve allows everything when blocking is off"() {
        expect:
        new RemoteUrlGuard(false, []).resolve('127.0.0.1').length > 0
    }

    def "resolve allows public literal"() {
        expect:
        new RemoteUrlGuard(true, []).resolve('8.8.8.8')[0].hostAddress == '8.8.8.8'
    }

    @Unroll
    def "allow list entry #entry permits #host"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, entry)

        when:
        def result = guard.resolve(host)

        then:
        result.length > 0

        where:
        entry                          | host
        'localhost'                    | 'localhost'
        'LOCALHOST'                    | 'localhost'
        '10.0.0.0/8'                   | '10.20.30.40'
        '10.20.30.40'                  | '10.20.30.40'
        '192.168.1.0/24, 10.0.0.0/8'   | '192.168.1.77'
        '127.0.0.0/8'                  | '127.0.0.1'
        '::1'                          | '::1'
        'fd00::/8'                     | 'fd12::1'
        '10.0.0.0/8'                   | '::ffff:10.2.3.4'
    }

    @Unroll
    def "allow list entry #entry does not permit #host"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, entry)

        when:
        guard.resolve(host)

        then:
        thrown(DestinationNotAllowedException)

        where:
        entry                  | host
        '10.0.0.0/8'           | '172.16.0.1'
        '10.0.0.0/8'           | '192.168.0.1'
        '10.0.0.0/9'           | '10.200.0.1'
        'example.com'          | '127.0.0.1'
        'not a valid / entry'  | '127.0.0.1'
        '10.0.0.0/33'          | '10.0.0.1'
        'someone.example/8'    | '10.0.0.1'
    }

    def "scheme validation"() {
        given:
        def guard = new RemoteUrlGuard(true, [])

        expect:
        guard.assertSchemeAllowed('http') == null
        guard.assertSchemeAllowed('HTTPS') == null

        when:
        guard.assertSchemeAllowed(scheme)

        then:
        def e = thrown(DestinationNotAllowedException)
        e.message == RemoteUrlGuard.SCHEME_NOT_ALLOWED

        where:
        scheme << ['file', 'ftp', 'gopher', 'jar', null, '']
    }

    def "assertUriAllowed rejects internal and non-http uris"() {
        given:
        def guard = new RemoteUrlGuard(true, [])

        when:
        guard.assertUriAllowed(new URI(uri))

        then:
        thrown(DestinationNotAllowedException)

        where:
        uri << ['http://127.0.0.1/x', 'http://[::1]:8080/x', 'http://169.254.1.1/x',
                'file:///var/data/other.json', 'ftp://8.8.8.8/x', 'http://localhost/x']
    }

    def "assertUriAllowed tolerates unresolvable host"() {
        when:
        new RemoteUrlGuard(true, []).assertUriAllowed(new URI('http://no-such-host.invalid/x'))

        then:
        noExceptionThrown()
    }

    def "fromConfig handles null and blank"() {
        expect:
        RemoteUrlGuard.fromConfig(true, null).isBlockingEnabled()
        RemoteUrlGuard.fromConfig(false, ' , ').resolve('127.0.0.1').length == 1
    }

    @Unroll
    def "numeric-looking allow list entry #entry is ignored, not treated as a host name"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, entry)

        expect: "the entry grants nothing"
        guard.isLiteralHostBlocked(host)

        where:
        entry          | host
        '127.1'        | '127.0.0.1'
        '0x7f.1'       | '127.0.0.1'
        '2130706433'   | '127.0.0.1'
        '0177.0.0.1'   | '127.0.0.1'
        '127.0.0.256'  | '127.0.0.1'
        '010.0.0.1'    | '10.0.0.1'
        '10.0.0.1.1'   | '10.0.0.1'
        '10'           | '10.0.0.1'
    }

    def "canonical IPv4 and IPv6 allow list entries are still honoured"() {
        expect:
        !RemoteUrlGuard.fromConfig(true, '127.0.0.1').isLiteralHostBlocked('127.0.0.1')
        !RemoteUrlGuard.fromConfig(true, '::1').isLiteralHostBlocked('[::1]')
    }

    def "allow list can override the newly blocked IPv6 ranges"() {
        expect:
        RemoteUrlGuard.fromConfig(true, '').isLiteralHostBlocked(host)
        !RemoteUrlGuard.fromConfig(true, cidr).isLiteralHostBlocked(host)

        where:
        host                | cidr
        '[2001:db8::1]'     | '2001:db8::/32'
        '[2001::1]'         | '2001::/32'
        '[100::1]'          | '100::/64'
        '[64:ff9b:1::1]'    | '64:ff9b:1::/48'
    }

    def "host name allow list entries match exactly and never by suffix"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, 'localhost')

        expect:
        !guard.isLiteralHostBlocked('localhost')
        !guard.isLiteralHostBlocked('LocalHost.')
        guard.isLiteralHostBlocked('sub.localhost')
        guard.isLiteralHostBlocked('a.b.localhost')
    }

    @Unroll
    def "isLiteralHostBlocked(#host) is #blocked"() {
        expect:
        new RemoteUrlGuard(true, []).isLiteralHostBlocked(host) == blocked

        where:
        host                    | blocked
        'localhost'             | true
        'LOCALHOST'             | true
        'localhost.'            | true
        'api.localhost'         | true
        '127.0.0.1'             | true
        '127.1'                 | true
        '127.0.1'               | true
        '2130706433'            | true
        '0x7f000001'            | true
        '0x7f.0.0.1'            | true
        '0177.0.0.1'            | true
        '017700000001'          | true
        '[::1]'                 | true
        '::1'                   | true
        '[::ffff:127.0.0.1]'    | true
        '[::ffff:7f00:1]'       | true
        '[fd00::1]'             | true
        '10.1.2.3'              | true
        '169.254.1.1'             | true
        '0'                     | true
        '0.0.0.0'               | true
        '255.255.255.255'       | true
        '8.8.8.8'               | false
        '134744072'             | true
        '[2001:4860:4860::8888]' | false
        'example.com'           | false
        'bad.de'                | false
        '1.2.3.4.5'             | true
        '999.1.1.1'             | true
        '0x08080808'            | true
        '010.8.8.8'             | true
        ''                      | false
        null                    | false
    }

    def "isLiteralHostBlocked honours disabled blocking and allow list"() {
        expect:
        !new RemoteUrlGuard(false, []).isLiteralHostBlocked('127.0.0.1')
        !new RemoteUrlGuard(false, []).isLiteralHostBlocked('localhost')
        !RemoteUrlGuard.fromConfig(true, '10.0.0.0/8').isLiteralHostBlocked('10.9.9.9')
        RemoteUrlGuard.fromConfig(true, '10.0.0.0/8').isLiteralHostBlocked('0xa.9.9.9')
        !RemoteUrlGuard.fromConfig(true, '10.0.0.0/8').isLiteralHostBlocked('11.0.0.1')
        RemoteUrlGuard.fromConfig(true, '10.0.0.0/8').isLiteralHostBlocked('172.16.0.1')
    }

    @Unroll
    def "resolve rejects noncanonical numeric host #host even when allow listed"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, '127.0.0.0/8, 8.0.0.0/8, localhost')

        when:
        guard.resolve(host)

        then:
        def e = thrown(DestinationNotAllowedException)
        e.message == RemoteUrlGuard.HOST_NOT_ALLOWED

        where:
        host << ['0177.0.0.1', '0x7f.1', '127.1', '2130706433', '0x7f000001', '017700000001', '0x08080808', '010.8.8.8']
    }

    def "noncanonical numeric hosts are only rejected while blocking is enabled"() {
        expect:
        new RemoteUrlGuard(false, []).resolve('127.1').length > 0
        !new RemoteUrlGuard(false, []).isLiteralHostBlocked('0177.0.0.1')
    }

    def "canonical dotted quad hosts and numeric looking names are unaffected"() {
        expect:
        new RemoteUrlGuard(true, []).resolve('8.8.8.8')[0].hostAddress == '8.8.8.8'
        !new RemoteUrlGuard(true, []).isLiteralHostBlocked('8.8.8.8')
        !new RemoteUrlGuard(true, []).isLiteralHostBlocked('123abc.example.com')
    }

    @Unroll
    def "allow list entry #entry and request host #host normalize case and trailing dot the same way"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, entry)

        expect:
        !guard.isLiteralHostBlocked(host)
        guard.resolve(host).length > 0

        where:
        entry          | host
        'localhost'    | 'localhost.'
        'localhost.'   | 'localhost'
        'LocalHost.'   | 'LOCALHOST'
        'localhost.'   | 'localhost.'
    }

    def "only a single trailing dot is ignored"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, 'localhost')

        when:
        guard.resolve('localhost..')

        then:
        thrown(Exception)
    }

    def "allow list entry #entry that normalizes to an empty host is ignored"() {
        given:
        def guard = RemoteUrlGuard.fromConfig(true, entry)

        when:
        guard.resolve('127.0.0.1')

        then:
        thrown(DestinationNotAllowedException)

        where:
        entry << ['.', '[]', ' . ']
    }

    def "resolve rejects a host that normalizes to empty"() {
        when:
        new RemoteUrlGuard(true, []).resolve(host)

        then:
        thrown(DestinationNotAllowedException)

        where:
        host << ['.', '[]']
    }

    def "assertUriAllowed in proxy mode fails closed for an unresolvable host"() {
        given:
        def guard = new RemoteUrlGuard(true, [])

        when:
        guard.assertUriAllowed(new URI('http://no-such-host.invalid/x'), true)

        then:
        def e = thrown(DestinationNotAllowedException)
        e.message == RemoteUrlGuard.HOST_NOT_ALLOWED
    }

    def "assertUriAllowed in proxy mode still allows resolvable public hosts and honours disabled blocking"() {
        expect:
        new RemoteUrlGuard(true, []).assertUriAllowed(new URI('http://8.8.8.8/x'), true) == null
        new RemoteUrlGuard(false, []).assertUriAllowed(new URI('http://no-such-host.invalid/x'), true) == null
    }

    def "assertUriAllowed in direct mode still tolerates an unresolvable host"() {
        when:
        new RemoteUrlGuard(true, []).assertUriAllowed(new URI('http://no-such-host.invalid/x'), false)

        then:
        noExceptionThrown()
    }
}
