package org.rundeck.app.data.options

import com.dtolabs.rundeck.core.http.ApacheHttpClient
import com.dtolabs.rundeck.core.options.RemoteJsonOptionRetriever
import com.dtolabs.rundeck.core.options.RemoteJsonResponse
import groovy.transform.CompileStatic
import org.rundeck.util.HttpClientCreator
import rundeck.services.ConfigurationService

/**
 * Retrieves remote option JSON (used at job save time) through {@link RemoteUrlFetcher}, so it gets the same
 * {@link RemoteUrlPolicy} protections as the interactive option loading path.
 */
@CompileStatic
class DefaultRemoteJsonOptionRetriever implements RemoteJsonOptionRetriever {
    /** Source of the remote URL security settings; when null secure defaults apply. */
    ConfigurationService configurationService

    @Override
    RemoteJsonResponse getRemoteJson(
            String url,
            int timeout,
            int contimeout,
            int retry = 5,
            boolean disableRemoteOptionJsonCheck = false
    ) {
        Map<String, Object> result = RemoteUrlFetcher.fetch(
                { -> new ApacheHttpClient() } as HttpClientCreator,
                url,
                null,
                timeout,
                retry,
                disableRemoteOptionJsonCheck,
                RemoteUrlPolicy.fromConfiguration(configurationService)
        )
        return toResponse(result)
    }

    /**
     * @param result fetcher result map
     * @return the equivalent response object
     */
    static RemoteJsonResponse toResponse(Map<String, Object> result) {
        RemoteJsonResponse response = new RemoteJsonResponse()
        response.json = result.json
        response.error = (String) result.error
        Map<String, Object> stats = (Map<String, Object>) result.stats
        if (stats) {
            RemoteJsonResponse.Stats target = response.stats
            target.url = (String) stats.url
            target.startTime = number(stats.startTime)
            target.finishTime = number(stats.finishTime)
            target.durationTime = number(stats.durationTime)
            target.httpStatusCode = (int) number(stats.httpStatusCode)
            target.httpStatusText = (String) stats.httpStatusText
            target.contentSHA1 = stats.contentSHA1 ? (String) stats.contentSHA1 : null
            target.contentLength = number(stats.contentLength)
            target.lastModifiedDate = stats.lastModifiedDate instanceof Date ? (Date) stats.lastModifiedDate : null
            target.lastModifiedDateTime = number(stats.lastModifiedDateTime)
        }
        return response
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L
    }
}
