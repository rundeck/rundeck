package org.rundeck.app.data.options

import com.dtolabs.rundeck.core.http.DestinationNotAllowedException
import com.dtolabs.rundeck.core.http.HttpClient
import com.dtolabs.rundeck.core.http.RequestProcessor
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.JsonPath
import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import org.apache.http.Header
import org.apache.http.HttpResponse
import org.apache.http.auth.UsernamePasswordCredentials
import org.apache.http.client.utils.DateUtils
import org.apache.http.client.utils.URIBuilder
import org.apache.http.client.utils.URIUtils
import org.rundeck.app.jobs.options.ApiTokenReporter
import org.rundeck.app.jobs.options.JobOptionConfigRemoteUrl
import org.rundeck.app.jobs.options.RemoteUrlAuthenticationType
import org.rundeck.util.HttpClientCreator

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Fetches remote job option JSON from an http(s) or file URL.
 * <p>
 * This is the single implementation behind both the job option editor/runtime path and the job-save
 * validation path. It enforces the {@link RemoteUrlPolicy}: internal destinations are rejected
 * (re-validated at connect time and on every redirect hop), redirects are followed manually up to a
 * limit, credentials are never sent to a different origin, the response size is capped, and
 * {@code file:} URLs are only readable beneath a configured base directory.
 */
@CompileStatic
@Slf4j
class RemoteUrlFetcher {
    private static final Set<Integer> REDIRECT_CODES = [301, 302, 303, 307, 308] as Set<Integer>
    static final String FILE_DISABLED = 'file: URLs are not enabled for remote options.'
    static final String FILE_NOT_ALLOWED = 'The file is not within the permitted directory.'
    static final String TOO_LARGE = 'The remote response exceeds the maximum allowed size.'
    static final String INVALID_FILE_URL = 'Invalid file URL.'
    static final String TOO_MANY_REDIRECTS = 'Too many redirects.'

    /**
     * Make a remote URL request and return the parsed JSON data and statistics for http requests.
     * The result map contains {@code json} and {@code stats}, or {@code error} (with optional stats).
     * Stats: url, startTime, httpStatusCode, httpStatusText, finishTime, durationTime, contentLength,
     * lastModifiedDate, contentSHA1.
     *
     * @param clientCreator creates the http client for each request hop
     * @param url URL to request
     * @param configRemoteUrl authentication/json filter configuration, may be null
     * @param timeout request timeout in seconds
     * @param retry unused, retained for signature compatibility
     * @param disableRemoteOptionJsonCheck when true the response content type is not verified
     * @param policy security policy; secure defaults are used when null
     * @return result map
     */
    static Map<String, Object> fetch(
            HttpClientCreator clientCreator,
            String url,
            JobOptionConfigRemoteUrl configRemoteUrl,
            int timeout,
            int retry,
            boolean disableRemoteOptionJsonCheck,
            RemoteUrlPolicy policy
    ) {
        RemoteUrlPolicy effective = policy ?: new RemoteUrlPolicy()
        log.debug("getRemoteJSON: ${cleanUrl(url)}, timeout: ${timeout}, retry: ${retry}")
        if (url.regionMatches(true, 0, 'http:', 0, 5) || url.regionMatches(true, 0, 'https:', 0, 6)) {
            return fetchHttp(clientCreator, url, configRemoteUrl, timeout, disableRemoteOptionJsonCheck, effective)
        } else if (url.regionMatches(true, 0, 'file:', 0, 5)) {
            return fetchFile(url, configRemoteUrl, effective)
        }
        throw new Exception("Unsupported protocol: " + cleanUrl(url))
    }

    /**
     * Masks the password in the userinfo of a URL of any scheme so it can be logged or reported.
     *
     * @param url URL possibly containing credentials
     * @return the URL with the password replaced by asterisks
     */
    private static String cleanUrl(String url) {
        return url.replaceAll('^([a-zA-Z][a-zA-Z0-9+.-]*://)([^:@/]+):[^@/]*@', '$1$2:****@')
    }

    /** Request credentials captured from the original URL, sent only to the original origin. */
    private static class Auth {
        String basicUser
        String basicPassword
        Map<String, String> headers = [:]
    }

    private static Map<String, Object> fetchHttp(
            HttpClientCreator clientCreator,
            String url,
            JobOptionConfigRemoteUrl configRemoteUrl,
            int timeout,
            boolean disableRemoteOptionJsonCheck,
            RemoteUrlPolicy policy
    ) {
        String cleanUrl = cleanUrl(url)
        Map<String, Object> stats = [:]
        Auth auth = new Auth()
        URI uri
        URL original
        try {
            original = new URL(url)
            if (original.userInfo) {
                uri = new URL(cleanUrl).toURI()
                UsernamePasswordCredentials cred = new UsernamePasswordCredentials(original.userInfo)
                auth.basicUser = cred.userName
                auth.basicPassword = cred.password
            } else if (configRemoteUrl && configRemoteUrl.authenticationType) {
                log.debug("getRemoteJSON using authentication")
                uri = applyConfiguredAuth(cleanUrl, configRemoteUrl, auth)
            } else {
                uri = original.toURI()
            }
        } catch (MalformedURLException e) {
            throw new Exception("Failed to configure base URL for authentication: " + e.getMessage(), e)
        }

        String originScheme = uri.scheme?.toLowerCase()
        String originHost = uri.host?.toLowerCase()
        int originPort = effectivePort(uri)
        stats.url = cleanUrl
        stats.startTime = System.currentTimeMillis()

        int hops = 0
        while (true) {
            try {
                policy.guard.assertUriAllowed(uri)
            } catch (DestinationNotAllowedException e) {
                log.warn("Remote option URL ${cleanUrl} rejected at hop ${hops}")
                return [error: e.message, stats: stats] as Map<String, Object>
            }
            boolean sameOrigin = uri.scheme?.toLowerCase() == originScheme &&
                                 uri.host?.toLowerCase() == originHost &&
                                 effectivePort(uri) == originPort

            HttpClient<HttpResponse> client = clientCreator.createClient()
            client.setFollowRedirects(false)
            client.setTimeout(timeout * 1000)
            client.setDestinationResolver(policy.guard)
            client.setUri(uri)
            if (sameOrigin) {
                if (auth.basicUser != null || auth.basicPassword != null) {
                    client.setBasicAuthCredentials(auth.basicUser, auth.basicPassword)
                }
                auth.headers.each { String k, String v -> client.addHeader(k, v) }
            }
            client.addHeader("Accept", "application/json")

            Map<String, Object> results = [:]
            String[] location = new String[1]
            client.execute({ HttpResponse response ->
                int resultCode = response.statusLine.statusCode
                if (REDIRECT_CODES.contains(resultCode)) {
                    Header locationHeader = response.getFirstHeader("Location")
                    if (locationHeader?.value) {
                        location[0] = locationHeader.value
                        return
                    }
                }
                results = processResponse(response, resultCode, stats, configRemoteUrl,
                                          disableRemoteOptionJsonCheck, policy.maxResponseBytes)
            } as RequestProcessor<HttpResponse>)

            if (location[0] == null) {
                return results
            }
            hops++
            if (hops > policy.maxRedirects) {
                return [error: TOO_MANY_REDIRECTS, stats: stats] as Map<String, Object>
            }
            try {
                uri = URIUtils.resolve(uri, location[0].trim())
            } catch (IllegalArgumentException ignored) {
                return [error: 'Invalid redirect location.', stats: stats] as Map<String, Object>
            }
        }
    }

    /**
     * Captures the configured authentication into {@code auth} and builds the request URI, adding the API key
     * query parameter when that is the configured token location.
     *
     * @param cleanUrl URL without credentials
     * @param configRemoteUrl authentication configuration
     * @param auth receives basic credentials and headers
     * @return the request URI
     */
    private static URI applyConfiguredAuth(String cleanUrl, JobOptionConfigRemoteUrl configRemoteUrl, Auth auth) {
        URIBuilder uriBuilder = new URIBuilder(cleanUrl)
        RemoteUrlAuthenticationType type = configRemoteUrl.getAuthenticationType()
        if (type == RemoteUrlAuthenticationType.BASIC) {
            auth.basicUser = configRemoteUrl.getUsername()
            auth.basicPassword = configRemoteUrl.getPassword()
        }
        if (type == RemoteUrlAuthenticationType.API_KEY) {
            if (configRemoteUrl.getApiTokenReporter() == ApiTokenReporter.HEADER) {
                auth.headers[configRemoteUrl.getKeyName()] = configRemoteUrl.getToken()
            } else {
                uriBuilder.addParameter(configRemoteUrl.getKeyName(), configRemoteUrl.getToken())
            }
        }
        if (type == RemoteUrlAuthenticationType.BEARER_TOKEN) {
            auth.headers['Authorization'] = "Bearer ${configRemoteUrl.getToken()}".toString()
        }
        return uriBuilder.build()
    }

    private static int effectivePort(URI uri) {
        if (uri.port != -1) {
            return uri.port
        }
        return 'https'.equalsIgnoreCase(uri.scheme) ? 443 : 80
    }

    private static Map<String, Object> processResponse(
            HttpResponse response,
            int resultCode,
            Map<String, Object> stats,
            JobOptionConfigRemoteUrl configRemoteUrl,
            boolean disableRemoteOptionJsonCheck,
            long maxBytes
    ) {
        stats.httpStatusCode = resultCode
        stats.httpStatusText = response.statusLine.reasonPhrase
        stats.finishTime = System.currentTimeMillis()
        stats.durationTime = (Long) stats.finishTime - (Long) stats.startTime
        long contentLength = response.getEntity().contentLength
        stats.contentLength = contentLength
        final Header header = response.getFirstHeader("Last-Modified")
        if (null != header) {
            stats.lastModifiedDate = DateUtils.parseDate(header.getValue())
        } else {
            stats.lastModifiedDate = ""
            stats.lastModifiedDateTime = ""
        }

        String reasonCode = response.statusLine.reasonPhrase
        if (resultCode < 200 || resultCode > 300) {
            stats.contentSHA1 = ""
            return [error: "Server returned an error response: ${resultCode} ${reasonCode}".toString(),
                    stats: stats] as Map<String, Object>
        }
        String resultType = response.getFirstHeader("Content-Type")?.getValue() ?: ''
        String type = resultType
        if (type.indexOf(";") > 0) {
            type = type.substring(0, type.indexOf(";")).trim()
        }
        if (!disableRemoteOptionJsonCheck && "application/json" != type) {
            return [error: "Unexpected content type received: " + resultType, stats: stats] as Map<String, Object>
        }
        if (contentLength > maxBytes) {
            return [error: TOO_LARGE, stats: stats] as Map<String, Object>
        }
        // when the limit is exceeded the connection is aborted instead of draining the rest of the body
        Closeable abort = response instanceof Closeable ? (Closeable) response : null
        String string = readLimited(response.getEntity().content, maxBytes, abort)
        if (string == null) {
            return [error: TOO_LARGE, stats: stats] as Map<String, Object>
        }
        if (contentLength < 0) {
            stats.contentLength = (long) string.getBytes(StandardCharsets.UTF_8).length
        }
        return parseResult(string, configRemoteUrl, stats)
    }

    private static Map<String, Object> parseResult(
            String string,
            JobOptionConfigRemoteUrl configRemoteUrl,
            Map<String, Object> stats
    ) {
        Map<String, Object> parseResult = remoteUrlParse(string, configRemoteUrl)
        if (parseResult.error) {
            return [error: parseResult.error] as Map<String, Object>
        }
        String parsed = (String) parseResult.string
        stats.contentSHA1 = parsed ? sha1(parsed) : ""
        return [json: parseResult.jsonElement, stats: stats] as Map<String, Object>
    }

    private static Map<String, Object> fetchFile(
            String url,
            JobOptionConfigRemoteUrl configRemoteUrl,
            RemoteUrlPolicy policy
    ) {
        if (!policy.fileBaseDir) {
            return [error: FILE_DISABLED] as Map<String, Object>
        }
        Map<String, Object> stats = [url: url] as Map<String, Object>
        File srfile
        try {
            File base = new File(policy.fileBaseDir).canonicalFile
            srfile = new File(new URI(url)).canonicalFile
            if (!srfile.toPath().startsWith(base.toPath())) {
                log.warn("Remote option file URL rejected: path is outside ${base}")
                return [error: FILE_NOT_ALLOWED] as Map<String, Object>
            }
        } catch (IllegalArgumentException | URISyntaxException | IOException | SecurityException e) {
            log.warn("Remote option file URL could not be resolved: ${e.class.simpleName}")
            return [error: INVALID_FILE_URL] as Map<String, Object>
        }
        if (!srfile.isFile() || !srfile.canRead()) {
            return [error: 'The file does not exist or is not readable.'] as Map<String, Object>
        }
        if (srfile.length() > policy.maxResponseBytes) {
            return [error: TOO_LARGE] as Map<String, Object>
        }
        stats.startTime = System.currentTimeMillis()
        String string
        try {
            string = readLimited(new FileInputStream(srfile), policy.maxResponseBytes)
        } catch (IOException | SecurityException e) {
            log.warn("Remote option file could not be read: ${e.class.simpleName}")
            return [error: INVALID_FILE_URL] as Map<String, Object>
        }
        stats.finishTime = System.currentTimeMillis()
        stats.durationTime = (Long) stats.finishTime - (Long) stats.startTime
        if (string == null) {
            return [error: TOO_LARGE, stats: stats] as Map<String, Object>
        }
        Map<String, Object> parseResult = remoteUrlParse(string, configRemoteUrl)
        if (parseResult.error) {
            return [error: parseResult.error, stats: stats] as Map<String, Object>
        }
        String parsed = (String) parseResult.string
        stats.contentSHA1 = parsed ? sha1(parsed) : ""
        stats.contentLength = srfile.length()
        stats.lastModifiedDate = new Date(srfile.lastModified())
        stats.lastModifiedDateTime = srfile.lastModified()
        return [json: parseResult.jsonElement, stats: stats] as Map<String, Object>
    }

    /**
     * Reads a stream fully, closing it, as UTF-8 text.
     *
     * @param stream the stream to read
     * @param maxBytes maximum number of bytes to accept
     * @return the text, or null when more than {@code maxBytes} bytes were available
     */
    static String readLimited(InputStream stream, long maxBytes) {
        return readLimited(stream, maxBytes, null)
    }

    /**
     * Reads a stream fully as UTF-8 text. When more than {@code maxBytes} bytes are available and
     * {@code abort} is given, {@code abort} is closed and the stream is left untouched: closing a
     * network stream would read the remainder of the body, which for a chunked response without a
     * declared length may never end. Otherwise the stream is closed.
     *
     * @param stream the stream to read
     * @param maxBytes maximum number of bytes to accept
     * @param abort closed instead of the stream when the limit is exceeded, for example the http
     *              response, which drops the connection without consuming the body; may be null
     * @return the text, or null when more than {@code maxBytes} bytes were available
     */
    static String readLimited(InputStream stream, long maxBytes, Closeable abort) {
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        byte[] buffer = new byte[8192]
        long total = 0
        boolean aborted = false
        try {
            int size = stream.read(buffer)
            while (size != -1) {
                total += size
                if (total > maxBytes) {
                    if (abort != null) {
                        aborted = true
                        try {
                            abort.close()
                        } catch (IOException ignored) {
                            // the connection is being dropped anyway
                        }
                    }
                    return null
                }
                out.write(buffer, 0, size)
                size = stream.read(buffer)
            }
        } finally {
            if (!aborted) {
                stream.close()
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /**
     * Parses the payload as JSON, applying the optional JSON path filter.
     *
     * @param payload response text
     * @param jobOptionConfigRemoteUrl configuration holding the optional json filter
     * @return map with jsonElement and string, or error
     */
    static Map<String, Object> remoteUrlParse(String payload, JobOptionConfigRemoteUrl jobOptionConfigRemoteUrl) {
        String jsonFilter = jobOptionConfigRemoteUrl?.getJsonFilter()
        if (!jsonFilter) {
            return [jsonElement: grails.converters.JSON.parse(payload), string: payload] as Map<String, Object>
        }
        def jpath = JsonPath.using(Configuration.defaultConfiguration())
        try {
            def jsonFilterResult = jpath.parse(payload).read(jsonFilter)
            return [jsonElement: jsonFilterResult, string: jsonFilterResult.toString()] as Map<String, Object>
        } catch (Exception e) {
            return [error: e.getMessage()] as Map<String, Object>
        }
    }

    private static String sha1(String text) {
        byte[] digest = MessageDigest.getInstance('SHA-1').digest(text.getBytes(StandardCharsets.UTF_8))
        StringBuilder sb = new StringBuilder()
        digest.each { byte b -> sb.append(String.format('%02x', b)) }
        return sb.toString()
    }
}
