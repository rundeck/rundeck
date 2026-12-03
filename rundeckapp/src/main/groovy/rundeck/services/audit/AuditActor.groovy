package rundeck.services.audit

import groovy.transform.CompileStatic
import groovy.transform.Immutable

/**
 * The user, and the roles, on whose behalf an audited action is taken.
 * Captured on the request thread so it can travel with an audit event that
 * is published or dispatched from another thread.
 */
@CompileStatic
@Immutable
class AuditActor {
    /** Name of the acting user, never null for a resolved actor. */
    String username
    /** Roles of the acting user, possibly empty. */
    List<String> roles
}
