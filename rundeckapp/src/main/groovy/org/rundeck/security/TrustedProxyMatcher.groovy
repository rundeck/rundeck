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
package org.rundeck.security

import groovy.transform.CompileStatic
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.regex.Pattern

/**
 * Matches a TCP peer address against an operator-supplied list of trusted proxies, given as IP literals
 * and/or CIDR ranges (IPv4 and IPv6), comma separated. Hostnames are never resolved: an entry that is not a
 * literal address or CIDR range is malformed, is skipped with a WARN, and never matches anything.
 *
 * Used by {@link RundeckPreauthenticationRequestHeaderFilter} to decide whether the user and role headers of
 * a request can be trusted.
 */
@CompileStatic
class TrustedProxyMatcher {
    private static final Logger LOG = LoggerFactory.getLogger(TrustedProxyMatcher)
    private static final Pattern IPV4 = Pattern.compile(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/)
    private static final Pattern IPV6 = Pattern.compile(/^[0-9a-fA-F:.]+$/)

    /** An accepted entry: the network address bytes and the prefix length in bits. */
    private static class Range {
        final byte[] network
        final int prefix

        Range(byte[] network, int prefix) {
            this.network = network
            this.prefix = prefix
        }

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false
            }
            int fullBytes = prefix.intdiv(8)
            for (int i = 0; i < fullBytes; i++) {
                if (address[i] != network[i]) {
                    return false
                }
            }
            int rest = prefix % 8
            if (rest == 0) {
                return true
            }
            int mask = (0xFF << (8 - rest)) & 0xFF
            return (address[fullBytes] & mask) == (network[fullBytes] & mask)
        }
    }

    private final List<Range> ranges = []
    /** The entries that were skipped as malformed. */
    final List<String> rejectedEntries = []

    /**
     * @param spec comma separated IPs and/or CIDR ranges; null or blank gives a matcher that matches nothing
     */
    TrustedProxyMatcher(String spec) {
        spec?.split(',')?.each { String raw ->
            String entry = raw.trim()
            if (!entry) {
                return
            }
            Range range = parseEntry(entry)
            if (range) {
                ranges << range
            } else {
                rejectedEntries << entry
                LOG.warn("Ignoring malformed trusted proxy entry '${entry}': expected an IP address or CIDR range")
            }
        }
    }

    /** @return true if the peer address is inside at least one accepted entry */
    boolean matches(String peerAddress) {
        byte[] address = parseAddress(peerAddress?.trim())
        if (address == null) {
            return false
        }
        return ranges.any { Range r -> r.contains(address) }
    }

    /** @return the number of entries that were accepted */
    int size() {
        ranges.size()
    }

    private static Range parseEntry(String entry) {
        String addr = entry
        Integer prefix = null
        int slash = entry.indexOf('/')
        if (slash >= 0) {
            addr = entry.substring(0, slash)
            String p = entry.substring(slash + 1)
            if (!p.matches(/\d{1,3}/)) {
                return null
            }
            prefix = Integer.parseInt(p)
        }
        byte[] bytes = parseAddress(addr)
        if (bytes == null) {
            return null
        }
        int max = bytes.length * 8
        if (prefix == null) {
            prefix = max
        }
        if (prefix > max) {
            return null
        }
        return new Range(bytes, prefix)
    }

    /**
     * Parses an IP literal without any DNS lookup. IPv4-mapped IPv6 addresses are returned as 4 bytes so they
     * compare against IPv4 entries.
     */
    private static byte[] parseAddress(String text) {
        if (!text) {
            return null
        }
        int zone = text.indexOf('%')
        if (zone >= 0) {
            text = text.substring(0, zone)
        }
        def m = IPV4.matcher(text)
        if (m.matches()) {
            for (int g = 1; g <= 4; g++) {
                if (Integer.parseInt(m.group(g)) > 255) {
                    return null
                }
            }
        } else if (!(text.contains(':') && IPV6.matcher(text).matches())) {
            return null
        }
        try {
            return InetAddress.getByName(text).address
        } catch (UnknownHostException ignored) {
            return null
        }
    }
}
