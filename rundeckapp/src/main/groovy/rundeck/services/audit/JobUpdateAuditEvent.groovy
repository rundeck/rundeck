package rundeck.services.audit

class JobUpdateAuditEvent {
    String jobUuid
    String project
    String fullName
    boolean isnew
    /**
     * User who made the change, captured on the request thread when the event is created.
     * The event is handled by a subscriber that does not run on the request thread, where the
     * request is no longer available. Null when no user could be resolved.
     */
    String username
    /** Roles of {@link #username}, captured with it. */
    List<String> userRoles = []
}
