package org.rundeck.app.data.options

import com.dtolabs.rundeck.core.http.RemoteUrlGuard
import groovy.transform.CompileStatic
import rundeck.services.ConfigurationService

/**
 * Security policy applied when Rundeck fetches the values of a remote job option.
 * <p>
 * Configuration properties (the {@code rundeck.} prefix is implied by {@link ConfigurationService}):
 * <ul>
 * <li>{@code jobs.options.remoteUrl.blockInternalAddresses} (default {@code true}): reject hosts that
 * resolve to loopback, link-local, private, CGNAT or unique-local addresses.</li>
 * <li>{@code jobs.options.remoteUrl.allowedHosts} (default empty): comma separated host names, IP
 * literals or CIDR ranges that are exempt from the block.</li>
 * <li>{@code jobs.options.remoteUrl.fileBaseDir} (default unset): {@code file:} URLs are disabled unless
 * this directory is set; only files under it can be read.</li>
 * <li>{@code jobs.options.remoteUrl.maxResponseBytes} (default 10 MB): maximum response size, a positive
 * integer; a blank, non-numeric or out of range value falls back to the default.</li>
 * </ul>
 * These settings are bound in {@code RundeckConfigBase.JobOptionsConfig} and registered as system
 * configuration properties in {@code FeatureFlagConfigurable}.
 */
@CompileStatic
class RemoteUrlPolicy {
    static final String PROP_BLOCK_INTERNAL = 'jobs.options.remoteUrl.blockInternalAddresses'
    static final String PROP_ALLOWED_HOSTS = 'jobs.options.remoteUrl.allowedHosts'
    static final String PROP_FILE_BASE_DIR = 'jobs.options.remoteUrl.fileBaseDir'
    static final String PROP_MAX_RESPONSE_BYTES = 'jobs.options.remoteUrl.maxResponseBytes'
    static final int DEFAULT_MAX_REDIRECTS = 5
    static final long DEFAULT_MAX_RESPONSE_BYTES = 10L * 1024L * 1024L

    /** Decides which hosts may be contacted. */
    RemoteUrlGuard guard = new RemoteUrlGuard(true, [])
    /** Directory that {@code file:} URLs must stay under; {@code null} disables {@code file:} URLs. */
    String fileBaseDir
    /** Maximum number of redirects followed. */
    int maxRedirects = DEFAULT_MAX_REDIRECTS
    /** Maximum response size in bytes. */
    long maxResponseBytes = DEFAULT_MAX_RESPONSE_BYTES

    /**
     * Builds the policy from the application configuration. Secure by default when a property is unset.
     *
     * @param configurationService application configuration, may be null
     * @return the policy
     */
    static RemoteUrlPolicy fromConfiguration(ConfigurationService configurationService) {
        RemoteUrlPolicy policy = new RemoteUrlPolicy()
        if (configurationService == null) {
            return policy
        }
        boolean block = configurationService.getBoolean(PROP_BLOCK_INTERNAL, true)
        policy.guard = RemoteUrlGuard.fromConfig(block, configurationService.getString(PROP_ALLOWED_HOSTS, null))
        String baseDir = configurationService.getString(PROP_FILE_BASE_DIR, null)?.trim()
        policy.fileBaseDir = baseDir ?: null
        policy.maxResponseBytes = parseMaxResponseBytes(
            configurationService.getString(PROP_MAX_RESPONSE_BYTES, null)
        )
        return policy
    }

    /**
     * Parses the configured maximum response size without ever throwing, so a bad setting cannot break
     * job saves or option loading.
     *
     * @param value the raw configuration value, may be null or blank
     * @return the parsed size, or the default when the value is blank, not a number, not positive or
     * larger than {@link Integer#MAX_VALUE}
     */
    static long parseMaxResponseBytes(String value) {
        String text = value?.trim()
        if (!text) {
            return DEFAULT_MAX_RESPONSE_BYTES
        }
        try {
            int parsed = Integer.parseInt(text)
            return parsed > 0 ? parsed : DEFAULT_MAX_RESPONSE_BYTES
        } catch (NumberFormatException ignored) {
            return DEFAULT_MAX_RESPONSE_BYTES
        }
    }
}
