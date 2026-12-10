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
package com.dtolabs.rundeck.core.http;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Applies a destination policy to outbound requests.
 * <p>
 * When blocking is enabled, hosts that resolve to loopback, any-local, link-local
 * (169.254.0.0/16, fe80::/10), site-local/private (10/8, 172.16/12, 192.168/16),
 * carrier-grade NAT (100.64/10), IPv6 unique-local (fc00::/7), multicast, the
 * "this network" 0.0.0.0/8 range, IETF protocol assignments (192.0.0.0/24), benchmarking
 * (198.18.0.0/15), the documentation ranges (192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24)
 * and the reserved/broadcast range 240.0.0.0/4 are rejected. IPv4-mapped, IPv4-compatible,
 * NAT64 and 6to4 (2002::/16) IPv6 forms are unwrapped and checked as IPv4.
 * <p>
 * An allow list of host names, IP literals and CIDR ranges is exempt from the block. A host name
 * entry exempts every address that name resolves to, so only list names under your control.
 * Host name entries match exactly (case-insensitive); {@code example.com}
 * does not allow {@code sub.example.com}. Entries that look like an IP address but are not a
 * canonical dotted-quad IPv4 address or valid IPv6 address (for example {@code 127.1},
 * {@code 0x7f.1} or {@code 2130706433}) are logged and ignored rather than treated as host names.
 * Likewise a request host written in such a noncanonical numeric form is rejected outright while
 * blocking is enabled, because different components read those forms differently. Host names are
 * compared lower-cased with a single trailing dot ignored.
 * <p>
 * Instances are immutable and thread-safe.
 */
public class RemoteUrlGuard implements DestinationResolver {
    private static final Logger LOG = LoggerFactory.getLogger(RemoteUrlGuard.class);
    private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern CANONICAL_IPV4 =
        Pattern.compile("^(0|[1-9]\\d{0,2})(\\.(0|[1-9]\\d{0,2})){3}$");
    /** A label made only of numeric forms accepted by inet_aton: decimal, octal or 0x hex. */
    private static final Pattern NUMERIC_LABEL = Pattern.compile("^(\\d+|0[xX][0-9a-fA-F]*)$");

    /** Generic message used for every rejection, so no internal detail is revealed. */
    public static final String HOST_NOT_ALLOWED = "The remote URL host is not allowed.";
    /** Message used when the URL scheme is not http or https. */
    public static final String SCHEME_NOT_ALLOWED = "The remote URL scheme is not allowed.";

    private final boolean blockInternal;
    private final List<String> allowedHosts = new ArrayList<>();
    private final List<Cidr> allowedRanges = new ArrayList<>();

    /**
     * @param blockInternal when true, internal addresses are rejected unless allow listed
     * @param allowEntries  host names, IP literals or CIDR ranges exempt from the block; may be null.
     *                      Invalid entries are logged at warn level and skipped so that a bad
     *                      configuration value cannot prevent startup.
     */
    public RemoteUrlGuard(final boolean blockInternal, final Collection<String> allowEntries) {
        this.blockInternal = blockInternal;
        if (allowEntries != null) {
            for (String raw : allowEntries) {
                addEntry(raw);
            }
        }
    }

    /**
     * Builds a guard from a comma separated allow list.
     *
     * @param blockInternal when true, internal addresses are rejected unless allow listed
     * @param csvAllowList  comma separated hosts, IP literals or CIDR ranges; may be null or blank
     * @return a new guard
     */
    public static RemoteUrlGuard fromConfig(final boolean blockInternal, final String csvAllowList) {
        List<String> entries = new ArrayList<>();
        if (csvAllowList != null) {
            for (String part : csvAllowList.split(",")) {
                if (!part.trim().isEmpty()) {
                    entries.add(part.trim());
                }
            }
        }
        return new RemoteUrlGuard(blockInternal, entries);
    }

    private void addEntry(final String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }
        String entry = raw.trim();
        try {
            if (entry.contains("/")) {
                allowedRanges.add(Cidr.parse(entry));
            } else if (entry.contains(":")) {
                byte[] bytes = InetAddress.getByName(entry).getAddress();
                allowedRanges.add(new Cidr(bytes, bytes.length * 8));
            } else if (looksNumeric(entry)) {
                // numeric-looking entries must be canonical IPv4; never fall back to a host name
                allowedRanges.add(new Cidr(parseCanonicalIpv4(entry), 32));
            } else {
                String host = normalizeHost(entry);
                if (host.isEmpty()) {
                    LOG.warn("Ignoring empty remote URL allow list entry '{}'", entry);
                } else {
                    allowedHosts.add(host);
                }
            }
        } catch (IllegalArgumentException | UnknownHostException e) {
            LOG.warn("Ignoring invalid remote URL allow list entry '{}': {}", entry, e.getMessage());
        }
    }

    /**
     * @return true when every dot separated label is a decimal, octal or hexadecimal number, i.e. the
     * text could be read as an IPv4 address by inet_aton style parsers
     */
    private static boolean looksNumeric(final String text) {
        for (String label : text.split("\\.", -1)) {
            if (!NUMERIC_LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Normalizes a host for comparison: removes IPv6 brackets, lower-cases it and strips a single
     * trailing dot, so that allow list entries, save-time checks and connect-time checks agree.
     *
     * @param host a host name or IP literal
     * @return the normalized host
     */
    static String normalizeHost(final String host) {
        String name = stripBrackets(host.trim()).toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }
        return name;
    }

    /**
     * Detects a host written as an IPv4 address in anything other than canonical dotted-quad form, for
     * example octal ({@code 0177.0.0.1}), hexadecimal ({@code 0x7f.1}), short ({@code 127.1}) or a single
     * integer ({@code 2130706433}). Different components (this process, a proxy, the operating system)
     * read these forms differently, so they are treated as ambiguous.
     *
     * @param name a normalized host
     * @return true when every label is numeric but the text is not a canonical dotted-quad address
     */
    static boolean isNoncanonicalNumericHost(final String name) {
        if (name.isEmpty() || name.contains(":") || !looksNumeric(name)) {
            return false;
        }
        try {
            parseCanonicalIpv4(name);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static byte[] parseCanonicalIpv4(final String text) {
        if (!CANONICAL_IPV4.matcher(text).matches()) {
            throw new IllegalArgumentException("not a canonical IPv4 address");
        }
        String[] parts = text.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int value = Integer.parseInt(parts[i]);
            if (value > 255) {
                throw new IllegalArgumentException("IPv4 octet out of range");
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    /**
     * Parses an IP literal without any DNS lookup. Accepts IPv6 (optionally in brackets) and every
     * IPv4 form understood by inet_aton: dotted quad, short forms such as {@code 127.1}, a single
     * decimal number, and octal or hexadecimal components.
     *
     * @return the address, or null when the text is not an IP literal
     */
    static InetAddress parseLiteral(final String text) {
        String host = stripBrackets(text);
        try {
            if (host.contains(":")) {
                return InetAddress.getByName(host);
            }
            if (!looksNumeric(host)) {
                return null;
            }
            String[] parts = host.split("\\.", -1);
            if (parts.length > 4) {
                return null;
            }
            long address = 0;
            for (int i = 0; i < parts.length; i++) {
                long value = parseNumericLabel(parts[i]);
                boolean last = i == parts.length - 1;
                long max = last ? (1L << (8 * (4 - i))) - 1 : 255;
                if (value < 0 || value > max) {
                    return null;
                }
                address |= last ? value : value << (8 * (3 - i));
            }
            return InetAddress.getByAddress(new byte[] {
                (byte) (address >> 24), (byte) (address >> 16), (byte) (address >> 8), (byte) address});
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static long parseNumericLabel(final String label) {
        try {
            if (label.length() > 1 && (label.startsWith("0x") || label.startsWith("0X"))) {
                return label.length() == 2 ? 0 : Long.parseLong(label.substring(2), 16);
            }
            if (label.length() > 1 && label.startsWith("0")) {
                return Long.parseLong(label.substring(1), 8);
            }
            return Long.parseLong(label);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Save-time check that looks only at the literal host and performs no DNS resolution. Returns true
     * when the host is {@code localhost} (or a {@code *.localhost} name) or an IP literal that is blocked,
     * and it is not allow listed. Other host names return false because they can only be judged
     * after resolution, which {@link #resolve(String)} does when the request is made.
     *
     * @param host host part of a URL, IPv6 literals may be bracketed
     * @return true when the literal host is rejected by the current policy
     */
    public boolean isLiteralHostBlocked(final String host) {
        if (!blockInternal || host == null || host.isEmpty()) {
            return false;
        }
        String name = normalizeHost(host);
        if (allowedHosts.contains(name)) {
            return false;
        }
        if (isNoncanonicalNumericHost(name)) {
            return true;
        }
        InetAddress literal = parseLiteral(name);
        if (literal != null) {
            return isBlocked(literal) && !isAllowListed(literal);
        }
        return name.equals("localhost") || name.endsWith(".localhost");
    }

    /**
     * @return true when internal addresses are rejected
     */
    @Override
    public boolean isBlockingEnabled() {
        return blockInternal;
    }

    /**
     * Verifies the URI uses http or https and that its host is permitted. A host that cannot be
     * resolved is not rejected here, the connection simply fails later; the connect-time check
     * installed through {@link HttpClient#setDestinationResolver} still applies.
     *
     * @param uri request URI
     * @throws DestinationNotAllowedException when the scheme or host is not permitted
     */
    public void assertUriAllowed(final URI uri) throws DestinationNotAllowedException {
        assertUriAllowed(uri, false);
    }

    /**
     * Verifies the URI uses http or https and that its host is permitted.
     * <p>
     * In direct mode a host that cannot be resolved is not rejected, because the connect-time resolver
     * validates the addresses actually used. In proxy mode the proxy, not this process, resolves the
     * target, so nothing validates it later: a host that cannot be resolved locally cannot be checked
     * and is rejected (fail closed).
     *
     * @param uri       request URI
     * @param proxyMode true when the request will be sent through a proxy
     * @throws DestinationNotAllowedException when the scheme or host is not permitted, or in proxy mode
     *                                        when the host cannot be resolved for validation
     */
    public void assertUriAllowed(final URI uri, final boolean proxyMode) throws DestinationNotAllowedException {
        assertSchemeAllowed(uri.getScheme());
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
        }
        try {
            resolve(host);
        } catch (UnknownHostException e) {
            if (proxyMode && blockInternal) {
                LOG.warn("Rejected remote URL host {}: it cannot be resolved for validation "
                         + "and the request uses a proxy",
                         host);
                throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
            }
        } catch (DestinationNotAllowedException e) {
            throw e;
        } catch (IOException e) {
            throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
        }
    }

    /**
     * @param scheme URI scheme
     * @throws DestinationNotAllowedException unless the scheme is http or https
     */
    public void assertSchemeAllowed(final String scheme) throws DestinationNotAllowedException {
        if (scheme == null
            || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new DestinationNotAllowedException(SCHEME_NOT_ALLOWED);
        }
    }

    /**
     * Resolves the host and rejects it when any resolved address is blocked.
     *
     * @param host DNS name or literal address
     * @return the resolved addresses
     * @throws DestinationNotAllowedException when blocked
     * @throws UnknownHostException           when the name cannot be resolved
     */
    @Override
    public InetAddress[] resolve(final String host) throws IOException {
        if (host == null || host.isEmpty()) {
            throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
        }
        String name = normalizeHost(host);
        if (name.isEmpty()) {
            throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
        }
        if (blockInternal && isNoncanonicalNumericHost(name)) {
            LOG.warn("Blocked remote URL host {}: ambiguous numeric address form", host);
            throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
        }
        InetAddress[] addresses = InetAddress.getAllByName(name);
        if (!blockInternal) {
            return addresses;
        }
        boolean hostAllowed = allowedHosts.contains(name);
        for (InetAddress address : addresses) {
            if (!hostAllowed && isBlocked(address) && !isAllowListed(address)) {
                LOG.warn("Blocked remote URL host {} which resolved to {}", host, address.getHostAddress());
                throw new DestinationNotAllowedException(HOST_NOT_ALLOWED);
            }
        }
        return addresses;
    }

    private static String stripBrackets(final String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private boolean isAllowListed(final InetAddress address) {
        InetAddress unwrapped = unwrap(address);
        for (Cidr range : allowedRanges) {
            if (range.matches(address) || range.matches(unwrapped)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param address a resolved address
     * @return true when the address is internal and must not be contacted (ignores the allow list)
     */
    public static boolean isBlocked(final InetAddress address) {
        return isBlockedRaw(address) || isBlockedRaw(unwrap(address));
    }

    private static boolean isBlockedRaw(final InetAddress address) {
        if (address.isAnyLocalAddress()
            || address.isLoopbackAddress()
            || address.isLinkLocalAddress()
            || address.isSiteLocalAddress()
            || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            int third = b[2] & 0xff;
            return first == 0                                            // 0.0.0.0/8 this network
                   || (first == 100 && (second & 0xc0) == 0x40)          // 100.64.0.0/10 carrier-grade NAT
                   || (first == 192 && second == 0 && third == 0)        // 192.0.0.0/24 IETF protocol assignments
                   || (first == 192 && second == 0 && third == 2)        // 192.0.2.0/24 documentation
                   || (first == 198 && (second & 0xfe) == 18)            // 198.18.0.0/15 benchmarking
                   || (first == 198 && second == 51 && third == 100)     // 198.51.100.0/24 documentation
                   || (first == 203 && second == 0 && third == 113)      // 203.0.113.0/24 documentation
                   || first >= 240;                                      // 240.0.0.0/4 reserved, incl. broadcast
        }
        return isBlockedIpv6Range(b);
    }

    /**
     * Checks the IPv6 ranges that are not covered by the {@link InetAddress} predicates.
     *
     * @param b the 16 address bytes
     * @return true for unique local (fc00::/7), Teredo (2001::/32), documentation (2001:db8::/32),
     * discard (100::/64) and local-use NAT64 (64:ff9b:1::/48) addresses
     */
    private static boolean isBlockedIpv6Range(final byte[] b) {
        if ((b[0] & 0xfe) == 0xfc) {                                       // fc00::/7 unique local
            return true;
        }
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) { // 2001::/32 Teredo
            return true;
        }
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && (b[3] & 0xff) == 0xb8) { // 2001:db8::/32 documentation
            return true;
        }
        if (b[0] == 0x01 && b[1] == 0x00 && allZero(b, 2, 8)) {            // 100::/64 discard-only
            return true;
        }
        return b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
               && b[4] == 0x00 && b[5] == 0x01;                            // 64:ff9b:1::/48 local-use NAT64
    }

    /**
     * Extracts the embedded IPv4 address from IPv4-mapped (::ffff:a.b.c.d), IPv4-compatible
     * (::a.b.c.d), NAT64 (64:ff9b::/96) and 6to4 (2002:aabb:ccdd::/48) IPv6 addresses.
     */
    static InetAddress unwrap(final InetAddress address) {
        if (!(address instanceof Inet6Address)) {
            return address;
        }
        byte[] b = address.getAddress();
        boolean mapped = allZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        boolean compat = allZero(b, 0, 12);
        boolean nat64 = b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                        && allZero(b, 4, 12);
        boolean sixToFour = b[0] == 0x20 && b[1] == 0x02;
        if (!(mapped || compat || nat64 || sixToFour)) {
            return address;
        }
        byte[] v4 = new byte[4];
        System.arraycopy(b, sixToFour ? 2 : 12, v4, 0, 4);
        try {
            return InetAddress.getByAddress(v4);
        } catch (UnknownHostException e) {
            return address;
        }
    }

    private static boolean allZero(final byte[] b, final int from, final int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** An address range in CIDR notation. */
    static final class Cidr {
        private final byte[] network;
        private final int prefix;

        Cidr(final byte[] network, final int prefix) {
            this.network = network;
            this.prefix = prefix;
        }

        static Cidr parse(final String text) {
            int slash = text.indexOf('/');
            String addr = text.substring(0, slash).trim();
            int prefix;
            try {
                prefix = Integer.parseInt(text.substring(slash + 1).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid prefix length");
            }
            byte[] bytes;
            if (addr.contains(":")) {
                try {
                    bytes = InetAddress.getByName(addr).getAddress();
                } catch (UnknownHostException e) {
                    throw new IllegalArgumentException("invalid address");
                }
            } else {
                bytes = parseCanonicalIpv4(addr);
            }
            if (prefix < 0 || prefix > bytes.length * 8) {
                throw new IllegalArgumentException("prefix length out of range");
            }
            return new Cidr(bytes, prefix);
        }

        boolean matches(final InetAddress address) {
            byte[] other = address.getAddress();
            if (other.length != network.length) {
                return false;
            }
            int fullBytes = prefix / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (other[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xff << (8 - rest)) & 0xff;
            return (other[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
