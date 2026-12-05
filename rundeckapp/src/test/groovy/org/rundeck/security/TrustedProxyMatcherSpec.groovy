package org.rundeck.security

import spock.lang.Specification
import spock.lang.Unroll

class TrustedProxyMatcherSpec extends Specification {
    @Unroll
    def "spec '#spec' peer '#peer' matches=#expected"() {
        expect:
        new TrustedProxyMatcher(spec).matches(peer) == expected

        where:
        spec                         | peer                  | expected
        '10.0.0.5'                   | '10.0.0.5'            | true
        '10.0.0.5'                   | '10.0.0.6'            | false
        '10.0.0.0/24'                | '10.0.0.200'          | true
        '10.0.0.0/24'                | '10.0.1.1'            | false
        '10.0.0.0/23'                | '10.0.1.1'            | true
        '192.168.1.0/25'             | '192.168.1.127'       | true
        '192.168.1.0/25'             | '192.168.1.128'       | false
        '0.0.0.0/0'                  | '8.8.8.8'             | true
        '127.0.0.1, 10.0.0.0/8'      | '10.9.9.9'            | true
        ' 127.0.0.1 ,10.0.0.0/8 '    | '127.0.0.1'           | true
        '::1'                        | '::1'                 | true
        '::1'                        | '::2'                 | false
        'fd00::/8'                   | 'fd12:3456::1'        | true
        'fd00::/8'                   | 'fe80::1'             | false
        '2001:db8::/32'              | '2001:db8:ffff::1'    | true
        '2001:db8::/32'              | '2001:db9::1'         | false
        '10.0.0.0/8'                 | '::ffff:10.1.2.3'     | true
        '10.0.0.0/8'                 | '2001:db8::1'         | false
        '::1'                        | '10.0.0.1'            | false
        '::1'                        | '0:0:0:0:0:0:0:1'     | true
        'fe80::/10'                  | 'fe80::1%eth0'        | true
        '10.0.0.0/8'                 | null                  | false
        '10.0.0.0/8'                 | ''                    | false
        '10.0.0.0/8'                 | 'not-an-ip'           | false
    }

    @Unroll
    def "malformed entry '#entry' is ignored and rejected, never matches"() {
        when:
        def m = new TrustedProxyMatcher(entry)

        then:
        m.size() == 0
        m.rejectedEntries == [entry]
        !m.matches('10.0.0.1')
        !m.matches('127.0.0.1')

        where:
        entry << ['proxy.example.com', '10.0.0.0/33', '10.0.0.0/abc', '10.0.0.256', '::1/129', '10.0/8', '1.2.3.4/', '/8', 'gggg::1']
    }

    def "good entries survive next to malformed ones"() {
        when:
        def m = new TrustedProxyMatcher('bogus, 10.0.0.0/8 ,,10.0.0.0/99')

        then:
        m.size() == 1
        m.rejectedEntries == ['bogus', '10.0.0.0/99']
        m.matches('10.2.3.4')
        !m.matches('11.0.0.1')
    }

    def "null and blank spec match nothing"() {
        expect:
        new TrustedProxyMatcher(spec).size() == 0
        !new TrustedProxyMatcher(spec).matches('10.0.0.1')

        where:
        spec << [null, '', '  ,  ']
    }
}
