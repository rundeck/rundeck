package rundeck.services.events

import grails.gorm.transactions.Transactional
import org.springframework.context.event.EventListener
import org.springframework.security.authentication.event.AuthenticationFailureServiceExceptionEvent
import org.springframework.security.authentication.event.AuthenticationSuccessEvent
import org.springframework.security.core.Authentication
import org.springframework.security.web.authentication.logout.LogoutHandler
import rundeck.services.FrameworkService
import rundeck.services.UserService

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

@Transactional
class UserActionService implements LogoutHandler{

    UserService userService

    @EventListener
    void handleAuthenticationSuccessEvent(AuthenticationSuccessEvent event) {
        if(extractUsername(event?.authentication) != null){
            String sessionId = null
            if(userService.isSessionIdRegisterEnabled()){
                sessionId = event.getSource()?.details?.sessionId
            }
            userService.registerLogin(extractUsername(event.authentication), sessionId)
        }else{
            log.error("Null user name on handleAuthenticationSuccessEvent")
        }
    }

    /**
     * Handles failed authentication events produced by JAAS login providers.
     * When {@code rundeck.jaaslogin=true}, Spring Security publishes
     * {@code AuthenticationFailureServiceExceptionEvent} for failed logins instead of
     * {@code AuthenticationFailureBadCredentialsEvent}, leaving a gap in login-failure tracking.
     *
     * @param event the JAAS authentication failure event
     */
    @EventListener
    void handleAuthenticationFailureServiceExceptionEvent(AuthenticationFailureServiceExceptionEvent event) {
        def username = extractUsername(event?.authentication)
        if (username != null) {
            log.warn("Failed login attempt (JAAS) for user: ${safeLogName(event?.authentication, username)}")
        } else {
            log.error("Null user name on handleAuthenticationFailureServiceExceptionEvent")
        }
    }

    @Override
    void logout(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        if(extractUsername(authentication) != null){
            userService.registerLogout(extractUsername(authentication))
        }else{
            log.error("Null user name on logout event")
        }
    }

    /** Placeholder logged in place of a bearer token. */
    static final String REDACTED_TOKEN = '[bearer token redacted]'

    /** Compact JWS/JWT shape: three base64url segments, the first one a JSON header ({@code eyJ...}). */
    private static final java.util.regex.Pattern JWT_SHAPE = ~/^eyJ[\w-]*\.[\w-]+\.[\w-]*$/

    /**
     * Returns the name that is safe to write to the log. A bearer-token authentication carries the raw
     * access token as its name, so it is replaced by a fixed placeholder; so is any name shaped like a JWT.
     *
     * @param authentication the failed authentication
     * @param username the name extracted from it
     * @return the username, or {@link #REDACTED_TOKEN} when it is a credential
     */
    static String safeLogName(Authentication authentication, String username) {
        if (authentication?.getClass()?.simpleName == 'BearerTokenAuthenticationToken' || JWT_SHAPE.matcher(username).matches()) {
            return REDACTED_TOKEN
        }
        return username
    }

    /**
     * Extracts the username from an authentication object without side effects.
     * Returns null if authentication is null or no username can be determined;
     * callers are responsible for logging when null is returned.
     */
    private static String extractUsername(Authentication authentication) {
        if (!authentication) return null
        if (authentication.name) return authentication.name
        if (authentication.principal instanceof String) return authentication.principal as String
        return authentication.principal?.name ?: null
    }
}
