package org.rundeck.app.monitoring

import com.dtolabs.rundeck.core.authentication.Username
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import groovy.transform.CompileStatic
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.core.auth.AuthConstants

import javax.security.auth.Subject

/**
 * Decides who may read the sensitive {@code /monitoring/*} endpoints (the metric list, the Prometheus scrape
 * and the full JVM thread dump).
 *
 * <p>By default the caller must be authenticated (session, or API token) and hold the system
 * {@code admin} or {@code app_admin} action. A Prometheus scraper must send an admin API token.
 */
@CompileStatic
class MonitoringAccessPolicy {

    /** Outcome of an access check. */
    static enum Access {
        /** The request may proceed. */
        ALLOWED,
        /** No authenticated user: answer 401. */
        UNAUTHENTICATED,
        /** Authenticated, but not an administrator: answer 403. */
        FORBIDDEN
    }

    /**
     * @param subject the authenticated subject of the request, or null
     * @param authContextProcessor resolves the authorization context of the subject
     * @return the access decision
     */
    static Access decide(Subject subject, AppAuthContextProcessor authContextProcessor) {
        if (subject == null || subject.getPrincipals(Username).isEmpty()) {
            return Access.UNAUTHENTICATED
        }
        UserAndRolesAuthContext authContext = authContextProcessor.getAuthContextForSubject(subject)
        boolean admin = authContextProcessor.authorizeApplicationResourceAny(
            authContext,
            AuthConstants.RESOURCE_TYPE_SYSTEM,
            [AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        )
        admin ? Access.ALLOWED : Access.FORBIDDEN
    }
}
