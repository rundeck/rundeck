package rundeck.interceptors

import com.dtolabs.rundeck.core.authentication.Group
import grails.compiler.GrailsCompileStatic
import org.rundeck.app.auth.RequiredRoleProvider
import org.rundeck.app.authentication.Token
import com.dtolabs.rundeck.core.authentication.Username
import groovy.transform.CompileStatic
import groovy.transform.PackageScope
import org.rundeck.app.access.InterceptorHelper
import org.rundeck.app.data.model.v1.authtoken.AuthenticationToken
import org.rundeck.app.data.model.v1.authtoken.AuthTokenType
import org.rundeck.app.data.model.v1.authtoken.SimpleTokenBuilder
import org.rundeck.web.infosec.AuthorizationRoleSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.security.core.context.SecurityContextHolder
import rundeck.data.util.AuthenticationTokenUtils
import rundeck.services.ApiService
import rundeck.services.ConfigurationService
import rundeck.services.UserService
import webhooks.Webhook

import javax.security.auth.Subject
import jakarta.servlet.ServletContext
import jakarta.servlet.http.HttpServletRequest
import java.util.stream.Collectors

class SetUserInterceptor {
    public static final String RUNNER_RQ_ATTRIB = "runnerRq"
    @Autowired
    ApplicationContext applicationContext
    InterceptorHelper interceptorHelper
    UserService userService
    ApiService apiService
    ConfigurationService configurationService

    int order = HIGHEST_PRECEDENCE + 30

    SetUserInterceptor() {
        matchAll().excludes(controller: 'user', action: '(logout|login|error|loggedout)')
                  //.excludes(controller: ~/$STATIC_ASSETS/)
        //The documentation seems to indicate that adding the above line should exclude
        // controllers matching that pattern but in practice it appears to
        //let them through, which is not desirable, so instead we do a manual match exclusion(see line 33)

    }
    boolean before() {
        // /monitoring is allowed so anonymous scrapes work while monitoringAuth is off.
        // When the flag is on, data paths must run subject setup so role changes are visible.
        if (interceptorHelper.matchesAllowedAsset(controllerName, request) && !monitoringDataAuthRequired()) {
            return true
        }
        if (request.pathInfo?.startsWith("/error")) {
            return true
        }
        if (request.api_version &&
            request.remoteUser &&
            !(configurationService.getBoolean("security.apiCookieAccess.enabled",false))){
            //disallow api access via normal login
            request.invalidApiAuthentication=true
            return false
        }
        // webhookType must be known before extracting authtoken: webhook URLs carry the token as a
        // path segment by design and must never be warned about or gated by the query-param switch below.
        boolean webhookType = controllerName == "webhook" && actionName == "post"

        def authtoken
        if (params.authtoken) {
            if (webhookType || configurationService.getBoolean("security.apiTokenQueryParamAuth.enabled", true)) {
                authtoken = Webhook.cleanAuthToken(params.authtoken)
                if (!webhookType) {
                    log.warn("API token authentication via URL query parameter (authtoken) is deprecated and may be removed in a future release; use the X-RunDeck-Auth-Token header instead. Token: ${AuthenticationTokenUtils.printable(authtoken)}")
                }
            } else {
                authtoken = request.getHeader('X-RunDeck-Auth-Token')
            }
        } else {
            authtoken = request.getHeader('X-RunDeck-Auth-Token')
        }
        boolean skipRequiredRoleCheck = false
        // /monitoring/* (metrics, prometheus, threaddump) accept an API token like the API does, and let an
        // unauthenticated request through so MonitoringController can answer 401 itself
        boolean monitoring = controllerName == "monitoring"

        if (request.userPrincipal && session.user!=request.userPrincipal.name) {
            session.user = request.userPrincipal.name

            Subject subject=createAuthSubject(request)

            request.subject = subject
            session.subject = subject
        } else if(request.remoteUser && session.subject &&
                configurationService.getBoolean("security.authorization.preauthenticated.enabled",false)){
            // Preauthenticated mode is enabled, handle upstream role changes
            Subject subject = createAuthSubject(request)
            request.subject = subject
            session.subject = subject
        } else if(request.remoteUser && session.subject &&
                !configurationService.getBoolean("security.authorization.preauthenticated.enabled",false)) {
            request.subject = session.subject
        } else if ((request.api_version || monitoring) && authtoken) {
            //allow authentication token to be used
            AuthenticationToken foundToken = lookupToken(authtoken, servletContext, webhookType)
            Set<String> roles = lookupTokenRoles(foundToken, servletContext) ?: ([] as Set<String>)
            String user = foundToken?.getOwnerName()

            skipRequiredRoleCheck = isRequiredRoleExempt(foundToken, webhookType)

            if (user){
                session.user = user
                request.authenticatedToken=authtoken
                request.authenticatedUser=user
                def subject = new Subject();
                subject.principals << new Username(user)

                roles.each{role->
                    subject.principals << new Group(role.trim());
                }
                if(foundToken){
                    subject.principals.add(new Token(foundToken.uuid, foundToken.type))
                }

                request.subject = subject
                session.subject = subject
            }else{
                request.subject=null
                session.subject=null
                session.user=null
                if(authtoken){
                    request.invalidAuthToken = "Token:" + AuthenticationTokenUtils.printable(authtoken)
                }
                request.authenticatedToken = null
                request.authenticatedUser = null
                request.invalidApiAuthentication = true
                if(authtoken){
                    log.error("Invalid API token used: ${AuthenticationTokenUtils.printable(authtoken)}");
                }else{
                    log.error("Unauthenticated API request");
                }
            }
        } else if (!request.remoteUser && monitoring) {
            //left to MonitoringController, which answers 401
            request.subject = null
        } else if (!request.remoteUser) {
            //unauthenticated request to an action
            if(request.api_version) {
                //api unauth response handled by AuthorizationInterceptor
                request.invalidApiAuthentication = true
            }else{
                response.status = 403
                request.errorCode = 'request.authentication.required'
                render view: '/common/error.gsp'
                return false
            }
        }

        def requiredRoles = loadRequiredRoles()
        if( !requiredRoles.isEmpty() && !skipRequiredRoleCheck){
            def requestGroups = request?.subject?.principals?.findAll { it instanceof Group } as List<Group>
            List<String> requestRoles = requestGroups.stream()
            .map{it.getName()}
            .collect(Collectors.toList())
            List<String> matchedRoles = new ArrayList<>(requiredRoles)
            matchedRoles.retainAll(requestRoles)
            if( matchedRoles.isEmpty()){
                log.error("User ${request.authenticatedUser ?: request.remoteUser} must have an allowed role to log in.")
                SecurityContextHolder.clearContext()
                request.logout()
                response.status = 403
                flash.loginErrorCode = 'user.not.allowed'
                render view: '/user/login.gsp'
                return false
            }
        }
        return true
    }

    boolean after() { true }

    void afterView() {
        // no-op
    }

    /**
     * True when this request is a monitoring data endpoint and
     * {@code rundeck.feature.monitoringAuth.enabled} is on.
     * Health and readiness stay on the anonymous allowlist.
     */
    private boolean monitoringDataAuthRequired() {
        boolean enabled = configurationService.getBoolean('feature.enableAll', false) ||
            configurationService.getBoolean('feature.monitoringAuth.enabled', false)
        if (!enabled) {
            return false
        }
        String uri = request.requestURI ?: ''
        String servletPath = request.servletPath ?: ''
        String pathInfo = request.pathInfo ?: ''
        return GATED_MONITORING_PATHS.any { String gated ->
            matchesGatedPath(uri, gated) || matchesGatedPath(servletPath, gated) || matchesGatedPath(pathInfo, gated)
        }
    }

    private static boolean matchesGatedPath(String path, String gated) {
        path == gated || path.startsWith(gated + '/')
    }

    private static final List<String> GATED_MONITORING_PATHS = [
        '/monitoring/metrics',
        '/monitoring/prometheus',
        '/monitoring/info',
        '/monitoring/threaddump',
    ]

    private Subject createAuthSubject(HttpServletRequest request) {
        def principal = request.userPrincipal
        def subject = new Subject();
        subject.principals << new Username(principal.name)

        //find AuthorizationRoleSource instances
        Map<String,AuthorizationRoleSource> type = applicationContext.getBeansOfType(AuthorizationRoleSource)
        def roleset = new HashSet<String>(userService.getUserGroupSourcePluginRoles(principal.name))
        type.each {name,AuthorizationRoleSource source->
            if(source.enabled) {
                def roles = source.getUserRoles(principal.name, request)
                if(roles){
                    roleset.addAll(roles)
                    log.debug("Accepting user role list from bean ${name} for ${principal.name}: ${roles}")
                }else{
                    log.debug("Empty role list from bean ${name} for ${principal.name}")
                }
            }else {
                log.debug("Role source not enabled, bean ${name}")
            }
        }
        subject.principals.addAll(roleset.collect{new Group(it)})
        subject
    }

    /**
     * Determine whether a token-authenticated request is exempt from the login requiredRole check.
     * Runner tokens on runner requests are exempt. Webhook tokens on webhook post requests are exempt:
     * their roles are the webhook's own roles, and the post is still authorized by ACL in WebhookController.
     * The token type is checked as well as the request type, because tokens from the static tokens file
     * can also be presented on these requests.
     * @param foundToken the token that authenticated the request, or null
     * @param webhookType true if the request is a webhook post
     * @return true if the requiredRole check should be skipped
     */
    @PackageScope
    @CompileStatic
    boolean isRequiredRoleExempt(AuthenticationToken foundToken, boolean webhookType) {
        if (request.getAttribute(RUNNER_RQ_ATTRIB) && foundToken?.type == AuthTokenType.RUNNER) {
            return true
        }
        return webhookType && foundToken?.type == AuthTokenType.WEBHOOK
    }

    /**
     * Look up the given authToken and return the associated username, or null
     * @param authtoken
     * @param context
     * @return
     */
    @PackageScope
    @CompileStatic
    AuthenticationToken lookupToken(String authtoken, ServletContext context, boolean webhookType) {
        if(!authtoken){
            return null
        }
        if (context.getAttribute("TOKENS_FILE_PROPS")) {
            Properties tokens = (Properties) context.getAttribute("TOKENS_FILE_PROPS")
            if(log.traceEnabled) log.trace("checking static tokens: ${tokens}")
            if (tokens[authtoken]) {
                def userLine = tokens[authtoken]
                def user = userLine.toString().split(",")[0]

                // create token facade.
                AuthenticationToken fileToken = fileTokenAdapter(
                        user,
                        authtoken
                )

                log.debug("loginCheck found user ${fileToken.ownerName} via tokens file, token: ${fileToken.printableToken}");
                return fileToken
            }
        }

        AuthenticationToken tokenobj = null
        if(webhookType) {
            tokenobj = apiService.tokenLookupWithType(authtoken,AuthTokenType.WEBHOOK)
        } else if(request.getAttribute(RUNNER_RQ_ATTRIB)) {
            tokenobj = apiService.tokenLookupWithType(authtoken, AuthTokenType.RUNNER)
        } else {
            tokenobj = apiService.tokenLookup(authtoken)
        }

        if (tokenobj) {
            if (AuthenticationTokenUtils.tokenIsExpired(tokenobj)) {
                log.debug("loginCheck token is expired ${tokenobj?.getOwnerName()}, ${tokenobj}");
                return null
            }
            log.debug("loginCheck found user ${tokenobj?.getOwnerName()} via DB, ${tokenobj}");
            return tokenobj
        }
        null
    }

    /**
     * Look up the given authToken and return the associated roles, or null
     * @param authtoken
     * @param context
     * @return
     */
    @CompileStatic
    private Set<String> lookupTokenRoles(AuthenticationToken authtoken, ServletContext context) {
        if(!authtoken){
            return null
        }
        if (context.getAttribute("TOKENS_FILE_PROPS")) {
            Properties tokens = (Properties) context.getAttribute("TOKENS_FILE_PROPS")
            if (tokens[authtoken.getToken()]) {
                List<String> roles = []
                def userLine = tokens[authtoken.getToken()]
                if(userLine.toString().split(",").length>1){
                    roles = userLine.toString().split(",").drop(1) as List
                }
                log.debug("loginCheck found roles ${roles} via tokens file, token: ${authtoken.printableToken}");
                return roles.stream().collect(Collectors.toSet());
            }
        }

        Set<String> tokenRoles = authtoken.getAuthRolesSet()
        if (tokenRoles && !tokenRoles.isEmpty()) {
            log.debug("loginCheck found roles ${tokenRoles} via DB, ${authtoken}");
            return tokenRoles
        }
        null
    }

    /**
     * Creates a token facade to manage tokens loaded from properties.
     * @param uuid UUID for the token
     * @param owner Owner username
     * @param token Token value
     * @return Token interface adapter.
     */
    private static AuthenticationToken fileTokenAdapter(
            final String owner,
            final String token
    ) {
        return new SimpleTokenBuilder()
        .setToken(token)
        .setUuid(token)
        .setCreator(owner)
        .setOwnerName(owner)
    }

    List<String> loadRequiredRoles() {
        var providers = applicationContext.getBeansOfType(RequiredRoleProvider).values()
        List<String> roles = new ArrayList<>();
        for (RequiredRoleProvider provider : providers) {
            roles.addAll(provider.getRequiredRoles());
        }
        roles.addAll(getRequiredRolesFromProps())
        return roles
    }

    /**
     * Get the required roles to authenticate with Rundeck's Server
     * from properties if there's any, and return a list with them.
     *
     * */
    @CompileStatic
    private List<String> getRequiredRolesFromProps(){
        List<String> rolesFromProps = []
        String requiredRoles = configurationService.getString("security.requiredRole","")
        if( requiredRoles ){
            rolesFromProps = requiredRoles.split(",").collect( it -> it.trim())
        }
        return rolesFromProps
    }

}
