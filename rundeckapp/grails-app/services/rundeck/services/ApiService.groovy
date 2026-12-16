/*
 * Copyright 2016 SimplifyOps, Inc. (http://simplifyops.com)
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

package rundeck.services

import com.dtolabs.rundeck.app.api.ApiVersions
import com.dtolabs.rundeck.core.authorization.AuthorizationUtil
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.authorization.Validation
import grails.compiler.GrailsCompileStatic
import grails.converters.JSON
import grails.gorm.transactions.Transactional
import com.dtolabs.rundeck.app.api.FormattedDate
import groovy.json.JsonBuilder
import groovy.json.JsonDelegate
import groovy.json.JsonGenerator
import groovy.transform.CompileStatic
import groovy.xml.MarkupBuilder
import org.rundeck.app.authorization.AppAuthContextEvaluator
import org.rundeck.app.data.model.v1.authtoken.AuthTokenMode
import org.rundeck.app.data.model.v1.authtoken.AuthTokenType
import org.rundeck.app.data.model.v1.authtoken.AuthenticationToken
import org.rundeck.app.data.model.v1.user.RdUser
import org.rundeck.app.data.model.v1.authtoken.SimpleTokenBuilder
import org.rundeck.app.data.providers.v1.authtoken.TokenDataProvider
import org.rundeck.app.web.WebUtilService
import org.rundeck.core.auth.AuthConstants
import org.rundeck.util.Sizes
import rundeck.Execution
import rundeck.data.util.AuthenticationTokenUtils
import rundeck.data.util.OptionsParserUtil

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.text.SimpleDateFormat
import java.time.Clock
import java.util.function.Consumer

class ApiService implements WebUtilService{
    public static final String APPLICATION_XML_CONTENT_TYPE = 'application/xml'
    public static final String JSON_CONTENT_TYPE = 'application/json'
    def messageSource
    def grailsLinkGenerator
    AppAuthContextEvaluator rundeckAuthContextEvaluator
    def configurationService
    def userService
    def executionService
    @Delegate
    WebUtilService rundeckWebUtil
    TokenDataProvider tokenDataProvider

    public static final Map<String,String> HTTP_METHOD_ACTIONS = Collections.unmodifiableMap (
            POST: AuthConstants.ACTION_CREATE,
            PUT: AuthConstants.ACTION_UPDATE,
            GET: AuthConstants.ACTION_READ,
            DELETE: AuthConstants.ACTION_DELETE
    )
    private String genRandomString() {
        return AuthenticationTokenUtils.generateSecureRandomString()
    }

    Clock systemClock = Clock.systemUTC()
    /**
     * Generate the expiration date for a token given the duration in seconds and an optional maximum.
     * @param tokenDuration requested duration in seconds (0 means use max, negative is rejected)
     * @param maxDuration maximum allowed duration in seconds (0 means no maximum)
     * @return map with [date: Date or null, max: boolean, error: String or null]
     */
    Map generateTokenExpirationDate(long tokenDuration, long maxDuration = 0L) {
        if (tokenDuration < 0) {
            return [date: null, max: false, error: "Invalid negative duration: ${tokenDuration}"]
        }
        long useTokenTime = maxDuration > 0 ? maxDuration : 0L
        boolean max = false
        if (tokenDuration > 0) {
            if (useTokenTime < 1 || tokenDuration <= useTokenTime) {
                useTokenTime = tokenDuration
            } else {
                max = true
            }
        }
        def newDate = null
        if (useTokenTime > 0) {
            def currentDate = systemClock.instant()
            newDate = Date.from(currentDate.plusSeconds(useTokenTime))
        }
        [date: newDate, max: max, error: null]
    }

    /**
     * Generate a new unique auth token for the user using the data from the referential token provided.
     *
     * @param ownerUser User entity for the token owner.
     * @param tokenData Token metadata.
     * @return Generated token.
     */
    private AuthenticationToken generateAuthToken(AuthenticationToken tokenData) {

        Set<String> roles = tokenData.getAuthRolesSet()
        Date expiration = tokenData.getExpiration()

        AuthTokenType tokenType = tokenData.type ?: AuthTokenType.USER
        AuthTokenMode tokenMode = AuthTokenMode.SECURED

        def uuid = UUID.randomUUID().toString()
        String newtoken = tokenData.token?:genRandomString()
        String encToken = AuthenticationTokenUtils.encodeTokenValue(newtoken, tokenMode)

        // regenerate if we find collisions.
        while (tokenDataProvider.tokenLookup(encToken) != null) {
            newtoken = genRandomString()
            encToken = AuthenticationTokenUtils.encodeTokenValue(newtoken, tokenMode)
        }

        SimpleTokenBuilder token1 =  new SimpleTokenBuilder()
                .setToken(newtoken)
                .setCreator(tokenData.creator)
                .setOwnerName(tokenData.ownerName)
                .setAuthRolesSet(roles)
                .setExpiration(expiration)
                .setType(tokenType)
                .setName(tokenData.name)
                .setUuid(uuid)

        String id = tokenDataProvider.create(token1);
        AuthenticationToken token = tokenDataProvider.getData(id)
        SimpleTokenBuilder createdToken = SimpleTokenBuilder.with(token)
        createdToken.clearToken  = newtoken

        return createdToken
    }

    /**
     * Return the resource definition for a job for use by authorization checks, using parameters as input
     * @param se
     * @return
     */
    def Map authResourceForUserToken(String username, Set<String> roles) {
        return AuthorizationUtil.resource(
                AuthConstants.TYPE_APITOKEN,
                [username: username, roles: AuthenticationTokenUtils.generateAuthRoles(roles)]
        )
    }
    /**
     * Find a token by UUID and creator
     */
    AuthenticationToken findUserTokenId(String creator, String id) {
        tokenDataProvider.findByUuidAndCreator(id, creator)
    }

    /**
     * Find a token by UUID and creator
     */
    List<AuthenticationToken> findUserTokensCreator(String creator) {
        tokenDataProvider.findAllByCreator(creator)
    }

    /**
     * Find a token by UUID
     */
    AuthenticationToken findTokenId(String id) {
        tokenDataProvider.getData(id)
    }

    /**
    /**
     * Generate an auth token
     * @param authContext user's own auth context
     * @param tokenTime time value for token expiration
     * @param tokenTimeUnit time unit for token expiration (h,m,s)
     * @param username owner name of token
     * @param tokenRoles role list for token, or null to use all owner roles (user token only)
     * @return
     */
    AuthenticationToken generateUserToken(
            UserAndRolesAuthContext authContext,
            long tokenTimeSeconds,
            String username,
            Set<String> roles,
            boolean forceExpiration = true,
            AuthTokenType tokenType = AuthTokenType.USER,
            String tokenName = null
    ) throws Exception {
        createUserToken(authContext, tokenTimeSeconds, null, username, roles, forceExpiration, tokenType, tokenName)
    }

    /**
     * Generate an auth token
     * @param authContext user's own auth context
     * @param tokenTime time value for token expiration
     * @param tokenTimeUnit time unit for token expiration (h,m,s)
     * @param username owner name of token
     * @param tokenRoles role list for token, or null to use all owner roles (user token only)
     * @return
     */
    AuthenticationToken createUserToken(
            UserAndRolesAuthContext authContext,
            long tokenTimeSeconds,
            String token,
            String username,
            Set<String> roles,
            boolean forceExpiration = true,
            AuthTokenType tokenType = null,
            String tokenName = null
    ) throws Exception {
        TokenRolesAuthCheck authed = checkTokenAuthorization(authContext, username, roles)
        if (!authed.authorized) {
            throw new Exception(authed.message)
        }
        def createTokenUser = authed.user
        roles = authed.roles

        Date newDate = null
        if (forceExpiration) {
            long maxTokenDuration = maxTokenDurationConfig(authed.selfOnly)
            def generate = generateTokenExpirationDate(tokenTimeSeconds, maxTokenDuration)
            if (generate.error) {
                throw new Exception(generate.error as String)
            }
            if (generate.max) {
                throw new Exception("Duration exceeds maximum allowed: " + maxTokenDuration)
            }
            newDate = generate.date
        }

        RdUser tokenOwner = userService.findOrCreateUser(createTokenUser)
        if (!tokenOwner) {
            throw new Exception("Couldn't find user: ${createTokenUser}")
        }
        return generateAuthToken(new SimpleTokenBuilder()
                .setToken(token)
                .setCreator(authContext.username)
                .setOwnerName(tokenOwner.login)
                .setAuthRolesSet(roles)
                .setExpiration(newDate)
                .setType(tokenType)
                .setName(tokenName))
    }

    /**
     * Result of checking whether a user may create an API token.
     */
    static class TokenRolesAuthCheck {
        String user
        Set<String> roles
        boolean authorized
        String message
        /**
         * True when the creator was authorized only by the self-service
         * {@link AuthConstants#ACTION_GENERATE_USER_TOKEN} action, and not as an admin or as a
         * service token generator. Such creators can only create tokens for themselves.
         */
        boolean selfOnly
    }

    /**
     *
     * @param authContext
     * @param username
     * @param roles
     * @return
     */
    public TokenRolesAuthCheck checkTokenAuthorization(
            UserAndRolesAuthContext authContext,
            String username,
            Set<String> roles
    ) {
        String createTokenUser = authContext.username
        def selfAuth = false
        def serviceAuth = false
        //admin auth allows generate of any user token with anhy roles
        def adminAuth = hasTokenAdminAuth(authContext)
        if (!adminAuth) {
            //service auth allows generate of any user token with additional service roles
            serviceAuth = hasTokenServiceGenerateAuth(authContext)
            if (!serviceAuth) {
                //self auth allows generate of self-owned token with any subset of self-owned roles
                selfAuth = hasTokenUserGenerateAuth(authContext)
            }
        }
        if (!(adminAuth || serviceAuth || selfAuth)) {
            return [authorized: false, message: "Unauthorized: generate API token"]
        }
        if (username) {
            if (adminAuth || serviceAuth) {
                createTokenUser = username
            } else if (username != authContext.username) {
                return [authorized: false, message: "Unauthorized: generate API token"]
            }
        }
        def userRoles = authContext.roles


        if (serviceAuth && roles) {
            //any roles not implicitly allowed by user's access level
            def extraRoles = roles - userRoles
            //authorize any extra roles
            if (extraRoles) {
                if (!rundeckAuthContextEvaluator.authorizeApplicationResource(
                        authContext,
                        authResourceForUserToken(createTokenUser, extraRoles),
                        AuthConstants.ACTION_CREATE
                )) {
                    return [authorized: false, message: "Unauthorized: create API token for $createTokenUser with " +
                                                        "roles: $roles"]

                }
            }
        } else if (!adminAuth) {
            if (roles && !userRoles.containsAll(roles)) {
                return [authorized: false, message: "Unauthorized: create API token for $createTokenUser with roles: $roles"]
            }
        }
        if (!roles) {
            if (username != authContext.username) {
                return [authorized: false, message: "Cannot create API token for $username: Roles are required"]
            } else if (username == authContext.username) {
                //default to user's own roles
                roles = authContext.roles
            }
        }
        [user: createTokenUser, roles: roles, authorized: true, selfOnly: selfAuth]
    }

    public boolean hasTokenUserGenerateAuth(UserAndRolesAuthContext authContext) {
        authorizedForTokenAction(authContext, AuthConstants.ACTION_GENERATE_USER_TOKEN)
    }

    public boolean hasTokenServiceGenerateAuth(UserAndRolesAuthContext authContext) {
        authorizedForTokenAction(authContext, AuthConstants.ACTION_GENERATE_SERVICE_TOKEN)
    }

    private boolean authorizedForTokenAction(UserAndRolesAuthContext authContext, String action) {
        rundeckAuthContextEvaluator.authorizeApplicationResource(
                authContext,
                AuthConstants.RESOURCE_TYPE_APITOKEN,
                action
        )
    }

    public boolean hasTokenAdminAuth(UserAndRolesAuthContext authContext) {
        rundeckAuthContextEvaluator.authorizeApplicationResourceAny(
                authContext,
                AuthConstants.RESOURCE_TYPE_APITOKEN,
                [AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        ) || rundeckAuthContextEvaluator.authorizeApplicationResourceAny(
                authContext,
                AuthConstants.RESOURCE_TYPE_USER,
                [AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        )
    }

    /**
     * @return the configured max token duration in seconds, or 0 if unset
     */
    public long maxTokenDurationConfig() {
        def string = configurationService.getString("api.tokens.duration.max", null)
        if (!Sizes.validTimeDuration(string)) {
            log.warn("Invalid configuration for rundeck.api.tokens.duration.max: " + string + ", using 30d")
            string = "30d"
        }
        try {
            return string ? Sizes.parseTimeDuration(string) : 0L
        } catch (ArithmeticException e) {
            log.warn("Overflow in rundeck.api.tokens.duration.max: " + string + ", using 30d")
            return Sizes.parseTimeDuration("30d")
        }
    }

    /**
     * Select the max token duration that applies to the token creator.
     *
     * Creators authorized only by the self-service generate action use
     * <code>rundeck.api.tokens.duration.max.self</code> when it is configured, otherwise they use the
     * same limit as everyone else. Admin and service token creators always use the global limit.
     *
     * @param selfOnly true if the creator can only create tokens for themselves
     * @return the max token duration in seconds, or 0 for no limit
     */
    public long maxTokenDurationConfig(boolean selfOnly) {
        if (selfOnly) {
            Long selfMax = maxSelfTokenDurationConfig()
            if (selfMax != null) {
                return selfMax
            }
        }
        return maxTokenDurationConfig()
    }

    /**
     * @return the configured max token duration in seconds for self-service token creators, 0 for no
     * limit, or null if <code>rundeck.api.tokens.duration.max.self</code> is unset or invalid
     */
    public Long maxSelfTokenDurationConfig() {
        String string = configurationService.getString("api.tokens.duration.max.self", null)?.trim()
        if (!string) {
            return null
        }
        if (!Sizes.validTimeDuration(string)) {
            log.warn("Invalid configuration for rundeck.api.tokens.duration.max.self: " + string +
                     ", using rundeck.api.tokens.duration.max")
            return null
        }
        try {
            return Sizes.parseTimeDuration(string)
        } catch (ArithmeticException e) {
            log.warn("Overflow in rundeck.api.tokens.duration.max.self: " + string +
                     ", using rundeck.api.tokens.duration.max")
            return null
        }
    }

    /**
     * @param authContext the user's auth context
     * @return true if the user can create API tokens only for themselves, i.e. has neither admin nor
     * service token generate authorization
     */
    public boolean isSelfOnlyTokenCreator(UserAndRolesAuthContext authContext) {
        !hasTokenAdminAuth(authContext) && !hasTokenServiceGenerateAuth(authContext)
    }




    def renderXml(Closure recall) {
        def writer = new StringWriter()
        def xml = new MarkupBuilder(writer)
        xml.with {
            recall.delegate = delegate
            recall.resolveStrategy=Closure.DELEGATE_FIRST
            recall()
        }
        return writer.toString()
    }

    /**
     * Render xml response
     * @param status status code to send
     * @param request
     * @param response
     * @param recall
     * @return
     */
    def renderSuccessXml(int status = 0, Boolean forceWrapper = false, HttpServletRequest request,
                             HttpServletResponse response, Closure recall) {

        if (status) {
            response.status = status
        }
        respondOutput(response, APPLICATION_XML_CONTENT_TYPE, renderXml(recall))
    }
    /**
     *
     * @param status
     * @param response
     * @param recall
     * @return
     * @deprecated use {@link #renderSuccessXml(javax.servlet.http.HttpServletRequest, javax.servlet.http.HttpServletResponse, groovy.lang.Closure)}
     */
    def renderSuccessXml(int status=0,HttpServletResponse response, Closure recall) {
       return renderSuccessXml (status,null,response,recall)
    }
    /**
     * @param recall
     * @return
     * @deprecated
     */
    def renderSuccessXml(Closure recall){
        return renderXml {
            result(success: "true", apiversion: ApiVersions.API_CURRENT_VERSION) {
                recall.delegate = delegate
                recall.resolveStrategy=Closure.DELEGATE_FIRST
                recall()
            }
        }
    }
    /**
     * Generator used for every JSON response built here.
     *
     * groovy.json.JsonBuilder does not consult the Grails converter configuration, so the Date
     * marshaller registered by ApiMarshallerRegistrar (added for RUN-4550) does not apply to it.
     * Without this generator it falls back to Groovy's own JSON_DATE_FORMAT,
     * "yyyy-MM-dd'T'HH:mm:ssZ", whose unquoted Z renders a numeric offset ("+0000") instead of
     * the literal "Z" the API has always published.
     */
    static final JsonGenerator API_JSON_GENERATOR = new JsonGenerator.Options()
            .dateFormat(FormattedDate.DEFAULT_DATE_FORMAT, Locale.US)
            .timezone("GMT")
            .build()

    /**
     * Render JSON to the response, using a builder with the closure
     * @param response
     * @param recall
     */
    def renderSuccessJson(HttpServletResponse response,Closure recall){
        response.contentType=JSON_CONTENT_TYPE
        response.characterEncoding='UTF-8'
        // Mirrors grails.web.JSONBuilder#buildRoot: if the closure doesn't call any
        // builder methods (e.g. it just returns a bean directly), fall back to
        // rendering the closure's own return value instead of an empty object.
        Closure cloned = (Closure) recall.clone()
        JsonDelegate jsonDelegate = new JsonDelegate()
        cloned.delegate = jsonDelegate
        cloned.resolveStrategy = Closure.DELEGATE_FIRST
        def returnValue = cloned.call()
        def content = jsonDelegate.content ?: returnValue
        JsonBuilder builder = new JsonBuilder(content, API_JSON_GENERATOR)
        def writer = response.writer
        writer << builder.toString()
        writer.flush()
        writer.close()
    }

    /**
     * Render a JSON array (not an object) to the response, given a pre-built list.
     * grails.web.JSONBuilder allowed switching its root to an array mid-closure via a bare
     * `element(...)` call; groovy.json.JsonBuilder's closure-based builder always produces an
     * object (via JsonDelegate), so a raw top-level array has to be rendered from an already-built
     * List instead.
     * @param response
     * @param list
     */
    def renderSuccessJsonArray(HttpServletResponse response, List list){
        response.contentType=JSON_CONTENT_TYPE
        response.characterEncoding='UTF-8'
        JsonBuilder builder = new JsonBuilder(API_JSON_GENERATOR)
        builder(list)
        def writer = response.writer
        writer << builder.toString()
        writer.flush()
        writer.close()
    }

    /**
     * Return the final portion of the request URI with the stripped extension restored
     * @param request request
     * @param paramValue value of final path parameter extracted via URL mapping, e.g. "/path/$paramValue**"
     * @return paramValue with stripped file extension restored, or paramValue if it had no file extension
     */
    public String restoreUriPath(HttpServletRequest request, String paramValue){
        def lastpath= request.forwardURI.substring(request.forwardURI.lastIndexOf('/')+1)
        def extension= lastpath.indexOf('.')>=0?lastpath.substring(lastpath.lastIndexOf('.')+1):null
        if(extension && request.forwardURI.endsWith(paramValue+'.'+extension)){
            return paramValue+'.'+extension
        }
        return paramValue
    }


    /**
     * Return an unauthorized response
     * @param response
     * @param code api code, default: 'api.error.item.unauthorized'
     * @param args args to message code
     * @return
     */
    def renderUnauthorized(HttpServletResponse response, List args, String code = 'api.error.item.unauthorized') {
        renderErrorFormat(
                response,
                [
                        status: HttpServletResponse.SC_FORBIDDEN,
                        code  : code,
                        args  : args
                ]
        )
    }

    /**
     * Require all specified parameters in the request, send json/xml response based on accept header
     * @param request
     * @param response
     * @param params list of parameters of which all must be present
     * @return false if requirement is not met, response will already have been made
     */
    def requireParameters(Map reqparams,HttpServletResponse response,List<String> params){
        def notfound=params.find{!reqparams[it]}
        if(notfound){
            renderErrorFormat(response, [status: HttpServletResponse.SC_BAD_REQUEST,
                    code: 'api.error.parameter.required', args: [notfound]])
            return false
        }
        return true
    }
    /**
     * Require any of the specified parameters in the request
     * @param request
     * @param response
     * @param params list of parameters of which one must be present
     * @return false if requirement is not met, response will already have been made
     */
    def requireAnyParameters(Map reqparams,HttpServletResponse response,List<String> params){
        def found=params.any{ reqparams[it]}
        if(!found){
            renderErrorFormat(response, [status: HttpServletResponse.SC_BAD_REQUEST,
                    code: 'api.error.parameter.required', args: ['Any of: '+params.join(', ')]])
            return false
        }
        return true
    }
    /**
     * Require a value exists, or respond with NOT FOUND, and format response as xml/json based on accept header
     * @param request
     * @param response
     * @param item
     * @param args arguments to error message: {@literal '{0} does not exist: {1}'}
     * @return false if requirement is not met, response will already have been made
     */
    def requireExistsFormat(HttpServletResponse response, Object item, List args) {
        if (!item) {
            renderErrorFormat(response, [status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist', args: args])
            return false
        }
        return true
    }
    /**
     * Require a value exists, or respond with NOT FOUND
     * @param request
     * @param response
     * @param item
     * @param args arguments to error message: {@literal '{0} does not exist: {1}'}
     * @return false if requirement is not met, response will already have been made
     */
    def requireExists(HttpServletResponse response, Object item, List args, String code=null) {
        if (!item) {
            renderErrorFormat(response, [status: HttpServletResponse.SC_NOT_FOUND,
                    code: code?:'api.error.item.doesnotexist', args: args])
            return false
        }
        return true
    }

    def requireAuthorized(authorized, HttpServletResponse response, Object[] args = []) {
        if (!authorized) {
            renderErrorFormat(response,
                              [
                                      status: HttpServletResponse.SC_FORBIDDEN,
                                      code  : "api.error.item.unauthorized",
                                      args  : args
                              ]
            )
        }
        return authorized
    }


    /**
     * in XML, render a file as a wrapped strings specified by a 'contents' entry/element
     * @param contentString
     * @param request
     * @param response
     * @param respFormat
     * @param delegate
     * @return
     */
    void renderWrappedFileContentsXml(
            String contentString,
            String respFormat,
            delegate
    )
    {
        delegate.'contents' {
            mkp.yieldUnescaped("<![CDATA[" + contentString.replaceAll(']]>', ']]]]><![CDATA[>') + "]]>")
        }
    }

    /**
     * Render json response for dir listing
     * @param path project file path
     * @param genpath closure called with path string to export the path
     * @param genhref closure called with path string to generate href
     * @param builder builder
     * @return
     */
     Map jsonRenderDirlist(String path,Closure genpath,Closure genhref,List<String>dirlist){
         def json = [:]
         json.path = genpath(path)
         json.type = 'directory'
         json.href = genhref(path)
         json.resources = dirlist.collect {dirpath->
             def e = ['path':genpath(dirpath),
                      'type':dirpath.endsWith('/')?'directory':'file',
                      'href': genhref(dirpath)]
             if(!dirpath.endsWith('/')) {
                 e.name = pathName(genpath(dirpath))
             }
             return e
         }
         return json
    }
    /**
     * Render xml response for dir listing
     * @param path project file path
     * @param genpath closure called with path string to export the path
     * @param genhref closure called with path string to generate href
     * @param builder builder
     * @return
     */
     void xmlRenderDirList(String path,Closure genpath,Closure genhref,List<String>dirlist,builder){
        builder.'resource'(
                path:genpath(path),
                type:'directory',
                href:genhref(path)) {

            delegate.'contents' {
                def builder2 = delegate
                dirlist.each { dirpath ->
                    def resmap = [
                            path: genpath(dirpath),
                            type: dirpath.endsWith('/') ? 'directory' : 'file',
                            href: genhref(dirpath)
                    ]
                    if (!dirpath.endsWith('/')) {
                        resmap.'name' = pathName(genpath(dirpath))
                    }
                    builder2.'resource'(resmap)
                }
            }
        }
    }
    String pathRmPrefix(String path,String prefix) {
        prefix&&path.startsWith(prefix)?path.substring(prefix.length()):path
    }

    String pathName(String path) {
        path.lastIndexOf('/')>=0?path.substring(path.lastIndexOf('/') + 1):path
    }

    Map renderJsonAclpolicyValidation(Validation validation){
        def json = [:]
        json.valid = validation.valid
        if(!validation.valid) {
            json.policies = validation.errors.keySet().sort().collect { ident ->
                [policy: ident, errors: validation.errors[ident]]
            }
        }
        return json
    }
    public void renderXmlAclpolicyValidation(Validation validation, builder){
        builder.'validation'(valid:validation.valid){
            validation.errors?.keySet().sort().each{ident->
                policy(id:ident){
                    validation.errors[ident].each{
                        delegate.error(it)
                    }
                }
            }
        }
    }
    /**
     * Render execution document for api response
     */
    public def respondExecutionsXml(HttpServletRequest request,HttpServletResponse response,execlist,paging=[:]) {
        renderSuccessXml(request,response){
            renderExecutionsXml(execlist, paging, delegate)
        }
    }
    /**
     * Render execution document for api response.
     * Fields added after a version, including {@code jobDeleted} (v57), follow the requested API version.
     */
    public def respondExecutionsJson(HttpServletRequest request,HttpServletResponse response,execlist,paging=[:]) {
        int apiVersion = getRequestApiVersion(request) ?: ApiVersions.API_CURRENT_VERSION
        renderSuccessJson(response){
            this.renderExecutionsJson(execlist, paging, delegate, apiVersion)
        }
    }
    /**
     * Render execution list xml given a List of executions, and a builder delegate
     * @param execlist list of Maps containing [execution:Execution, href: URL to execution, status: rendered status text, summary: rendered summary text]
     */
    public def renderExecutionsXml(execlist, paging = [:], delegate){
        def execAttrs = [count: execlist.size()]
        if (paging) {
            execAttrs.putAll(paging)
        }
        delegate.'executions'(execAttrs) {
            execlist.each { Map execdata ->

                def href=execdata.href
                def status=execdata.status
                def summary=execdata.summary
                Execution e = execdata.execution
                execution(
                        /** attributes   **/
                        id: e.id,
                        href: href,
                        permalink: execdata.permalink,
                        status: status,
                        project: e.project
                ) {
                    /** elements   */
                    user(e.user)
                    delegate.'date-started'(unixtime: e.dateStarted.time, w3cDateValue(e.dateStarted))
                    if (null != e.dateCompleted) {
                        delegate.'date-ended'(unixtime: e.dateCompleted.time, w3cDateValue(e.dateCompleted))
                    }

                    if(e.customStatusString){
                        customStatus(e.customStatusString)
                    }
                    if (e.cancelled) {
                        abortedby(e.abortedby ? e.abortedby : e.user)
                    }
                    if (e.scheduledExecution) {
                        def jobparams = [id: e.scheduledExecution.extid]
                        def avg = executionService.getAverageDuration(e.scheduledExecution.uuid)
                        if(avg > 0) {
                            jobparams.averageDuration = avg
                        }
                        jobparams.'href'=(apiHrefForJob(e.scheduledExecution))
                        jobparams.'permalink'=(guiHrefForJob(e.scheduledExecution))
                        job(jobparams) {
                            name(e.scheduledExecution.jobName)
                            group(e.scheduledExecution.groupPath ?: '')
                            project(e.scheduledExecution.project)
                            description(e.scheduledExecution.description)
                            if(e.argString){
                                options{
                                    OptionsParserUtil.parseOptsFromString(e.argString).each{ k, v->
                                        option(name:k,value:v)
                                    }
                                }
                            }
                        }
                    }
                    description(summary)
                    argstring(e.argString)
                    if(e.serverNodeUUID){
                        serverUUID(e.serverNodeUUID)
                    }
                    if(e.succeededNodeList){
                        successfulNodes{
                            e.succeededNodeList.split(',').each {
                                node(name:it)
                            }
                        }
                    }
                    if(e.failedNodeList){
                        failedNodes {
                            e.failedNodeList.split(',').each {
                                node(name: it)
                            }
                        }
                    }
                    if(e.retryAttempt){
                        retry(attempt:e.retryAttempt)
                    }
                    if(execdata.retryExecution){
                        retriedExecution{
                            execution(execdata.retryExecution)
                        }
                    }
                }
            }
        }
    }
    /**
     * Render execution list json given a List of executions, and a builder delegate.
     * {@code jobDeleted} is included from API v57. Earlier versions keep the payload from before that field existed.
     * @param execlist list of Maps containing [execution:Execution, href: URL to execution, status: rendered status text, summary: rendered summary text]
     * @param paging paging attributes
     * @param delegate JSON builder delegate
     * @param apiVersion requested API version. Callers without a versioned request use the current version, which includes jobDeleted
     */
    public def renderExecutionsJson(execlist, paging = [:], delegate, int apiVersion = ApiVersions.API_CURRENT_VERSION){
        def execAttrs = [count: execlist.size()]
        boolean isSingle=paging.single && execlist.size()==1
        if (paging) {
            execAttrs.putAll(paging)
        }
        def execarr= execlist.collect { Map execdata ->

                def href=execdata.href
                def status=execdata.status
                def summary=execdata.summary
                // Grails 7: Reload execution to ensure it's attached to session with valid ID
                // Pattern #39: Direct object use caused null IDs in API responses
                Execution e = Execution.get(execdata.execution.id)
                def execMap=[
                        /** attributes   **/
                        id: e.id,
                        href: href,
                        permalink: execdata.permalink,
                        status: status,
                        project: e.project,
                        executionType:e.executionType
                ]
            if(execdata.customStatus){
                execMap['customStatus']=execdata.customStatus
            }
                /** elements   */
                execMap.user=(e.user)
                execMap.'date-started'=[unixtime: e.dateStarted.time, date: w3cDateValue(e.dateStarted)]
                if (null != e.dateCompleted) {
                    execMap.'date-ended'=[unixtime: e.dateCompleted.time, date:w3cDateValue(e.dateCompleted)]
                }
                if (e.cancelled) {
                    execMap.abortedby=(e.abortedby ? e.abortedby : e.user)
                }
                if (e.scheduledExecution) {
                    def jobparams = [id: e.scheduledExecution.extid]
                    def avg = executionService.getAverageDuration(e.scheduledExecution.uuid)
                    if (avg > 0) {
                        jobparams.averageDuration = avg
                    }
                    execMap.job=jobparams
                    execMap.job.name=(e.scheduledExecution.jobName)
                    execMap.job.group=(e.scheduledExecution.groupPath ?: '')
                    execMap.job.project=(e.scheduledExecution.project)
                    execMap.job.description=(e.scheduledExecution.description)
                    if(e.argString){
                        execMap.job.options= OptionsParserUtil.parseOptsFromString(e.argString)
                    }
                    execMap.job.href=apiHrefForJob(e.scheduledExecution)
                    execMap.job.permalink=guiHrefForJob(e.scheduledExecution)
                }
                execMap.description=(summary)
                execMap.argstring=(e.argString)
                if(e.serverNodeUUID){
                    execMap.serverUUID=(e.serverNodeUUID)
                }
                if(e.succeededNodeList){
                    execMap.successfulNodes=e.succeededNodeList.split(',')
                }
                if(e.failedNodeList){
                    execMap.failedNodes=e.failedNodeList.split(',')
                }
                if(e.retryAttempt){
                    execMap.retryAttempt=e.retryAttempt
                }
                if(execdata.retryExecution){
                    execMap.retriedExecution=execdata.retryExecution
                }
                if(e.note){
                    execMap.note=e.note
                }
                if(apiVersion >= ApiVersions.V57){
                    execMap.jobDeleted = e.isJobDeleted()
                }
                execMap
            }

        if(!isSingle) {
            delegate.paging(execAttrs)
            delegate.executions(execarr)
        }else{
            execarr[0].each{k,v->
                delegate."$k"(v)
            }
        }
    }

    def w3cDateValue(Date date) {
        SimpleDateFormat dateFormater = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US);
        dateFormater.setTimeZone(TimeZone.getTimeZone("GMT"));
        return dateFormater.format(date);
    }

    String apiHrefForJob(def scheduledExecution) {
        return grailsLinkGenerator.link(controller: 'scheduledExecution',
                id: scheduledExecution.extid,
                params: [api_version:ApiVersions.API_CURRENT_VERSION],
                absolute: true)
    }
    String guiHrefForJob(def scheduledExecution) {
        return grailsLinkGenerator.link(controller: 'scheduledExecution',
                action:"show",
                id: scheduledExecution.extid,
                params: [project:scheduledExecution.project],
                absolute: true)
    }
    String apiHrefForExecution(Execution execution) {
        return grailsLinkGenerator.link(controller: 'execution', id: execution.id,
                params: [api_version: ApiVersions.API_CURRENT_VERSION],
                absolute: true)
    }
    String guiHrefForExecution(Execution execution) {
        return grailsLinkGenerator.link(
                controller: 'execution',
                id: execution.id,
                action: 'show',
                params: [project: execution.project],
                absolute: true
        )
    }

    def removeToken(final AuthenticationToken token) {

        def user = token.getOwnerName()
        def creator = token.getCreator() ?: user
        def id = token.getUuid()
        def oldAuthRoles = token.getAuthRolesSet()

        tokenDataProvider.delete(id)

        log.info("DELETED TOKEN ${id} (creator:$creator) User ${user} with roles: ${oldAuthRoles}")
    }

    /**
     * Find and remove AuthTokens by user id
     * @param userId
     * @return
     */
    @Transactional
    @CompileStatic
    def removeAllTokensByUser(String userId) {
        log.debug("Attempting to remove tokens for user: ${userId}")

        List<AuthenticationToken> tokenlist = tokenDataProvider.findAllByUserAndType(userId, AuthTokenType.USER)

        if(tokenlist) {
            tokenlist.forEach { token -> tokenDataProvider.delete(token.uuid)}
        }
        tokenlist.size()
    }

    /**
     * Find and remove AuthTokens created by creator that are expired
     * @param creator
     * @return
     */
    @Transactional
    def removeAllExpiredTokens(final String creator) {
        def now = Date.from(Clock.systemUTC().instant())
        List<AuthenticationToken> found = tokenDataProvider.findAllByCreatorAndExpirationLessThan(creator, now)
        if (found) {
            found.each {
                tokenDataProvider.delete(it.uuid)
            }
        }
        found.size()
    }

    /**
     * Find and remove all AuthTokens that are expired
     * @param creator
     * @return
     */
    @Transactional
    @CompileStatic
    def removeAllExpiredTokens() {
        def now = Date.from(Clock.systemUTC().instant())
        def found = tokenDataProvider.findAllByExpirationLessThan(now)
        if (found) {
            found.each {
                tokenDataProvider.delete(it.uuid)
            }
        }
        found.size()
    }

    @Transactional
    @CompileStatic
    AuthenticationToken findByTokenAndCreator(final String token, String creator){
        List<AuthenticationToken> userTokens =  tokenDataProvider.findAllByCreator(creator)
        return userTokens.find{it.getToken() == token}
    }

    @Transactional
    @CompileStatic
    AuthenticationToken tokenLookup(final String token){
        return tokenDataProvider.tokenLookup(token)
    }

    @Transactional
    @CompileStatic
    AuthenticationToken tokenLookupWithType(final String token, AuthTokenType type){
        return tokenDataProvider.tokenLookupWithType(token, type)
    }

    @Transactional
    @CompileStatic
    List<AuthenticationToken> listTokens(){
        return tokenDataProvider.list()
    }

    @Override
    void respondOutput(HttpServletResponse response, String contentType, String output) {
        response.setContentType(contentType)
        response.setCharacterEncoding('UTF-8')
        response.setHeader("X-Rundeck-API-Version", ApiVersions.API_CURRENT_VERSION.toString())
        def out = response.outputStream
        out << output
        out.flush()
    }

    @Override
    String extractResponseFormat(HttpServletRequest request, HttpServletResponse response, List<String> allowed) {
        return extractResponseFormat(request, response, allowed, null)
    }

    @Override
    String extractResponseFormat(HttpServletRequest request, HttpServletResponse response, List<String> allowed, String defformat) {
        // Accept header takes precedence: content negotiation should honor what the client asked
        // to receive, independent of the format of the request body it sent. Checking request.format
        // first (RUN-4790) meant a YAML-bodied request with Accept: application/json was answered
        // with raw YAML, since 'yaml' matched request.format before the Accept header was consulted.
        // HTTP media types are case-insensitive (RFC 7231), so normalize before matching.
        String acceptHeader = request.getHeader('Accept')?.toLowerCase()
        if (acceptHeader && allowed) {
            if (acceptHeader.contains('application/json') && allowed.contains('json')) {
                return 'json'
            }
            if (acceptHeader.contains('application/xml') && allowed.contains('xml')) {
                return 'xml'
            }
            boolean wantsYaml = acceptHeader.contains('application/yaml') || acceptHeader.contains('text/yaml')
            if (wantsYaml && allowed.contains('yaml')) {
                return 'yaml'
            }
            if (acceptHeader.contains('text/plain') && allowed.contains('text')) {
                return 'text'
            }
        }

        def requestFormat = request.format
        if (allowed && requestFormat && allowed.contains(requestFormat)) {
            return requestFormat
        }

        if (defformat) {
            return defformat
        }
        // Never hand back a format the caller did not allow. A dotted key path such as
        // /project/X/config/test.property makes Grails read 'property' as the URL extension, so
        // request.format is that extension rather than the request's content type. Returning it
        // left the caller's switch(respFormat) matching no case at all: the action rendered
        // nothing and the dispatcher answered 500 "Could not resolve view with name '<action>'".
        // Call sites that pass a defformat never reach this branch.
        if (allowed && requestFormat) {
            return allowed.first()
        }
        return requestFormat ?: 'json'
    }

    @Override
    void renderErrorFormat(HttpServletResponse response, Map<String, Object> error) {
        def format = error.format ?: 'json'
        if (format == 'xml') {
            renderErrorXml(response, error)
        } else {
            renderErrorJson(response, error)
        }
    }

    @Override
    void renderErrorJson(HttpServletResponse response, Map<String, Object> error) {
        def status = error.status
        if (status instanceof Integer) {
            response.setStatus(status)
        }
        def result = [
            error: true,
            apiversion: ApiVersions.API_CURRENT_VERSION,
            errorCode: error.code ?: 'api.error.unknown'
        ]
        if (error.message) {
            result.message = error.message
        } else if (error.code) {
            result.message = messageSource.getMessage(
                error.code.toString(),
                error.args as Object[] ?: null,
                error.code.toString(),
                null
            )
        }
        if (error.args) {
            result.args = error.args
        }
        respondOutput(response, JSON_CONTENT_TYPE, groovy.json.JsonOutput.toJson(result))
    }

    @Override
    void renderErrorXml(HttpServletResponse response, Map<String, Object> error) {
        def status = error.status
        if (status instanceof Integer) {
            response.setStatus(status)
        }
        def message = error.message ?: messageSource.getMessage(
            error.code?.toString() ?: 'api.error.unknown',
            error.args as Object[] ?: null,
            error.code?.toString() ?: 'api.error.unknown',
            null
        )
        def xml = renderXml {
            result(error: 'true', apiversion: ApiVersions.API_CURRENT_VERSION) {
                delegate.'error'(code: error.code ?: 'api.error.unknown') {
                    delegate.'message'(message)
                }
            }
        }
        respondOutput(response, APPLICATION_XML_CONTENT_TYPE, xml)
    }

    @Override
    void respondError(
        final HttpServletRequest request,
        final HttpServletResponse response,
        String code,
        int status,
        List<?> args
    ) {
        renderErrorFormat(response, [
            status: status,
            code: code,
            args: args?.toArray()
        ])
    }

    @Override
    Integer getRequestApiVersion(HttpServletRequest request) {
        def attribute = request.getAttribute('api_version')
        if (attribute instanceof Integer) {
            return attribute
        }
        return null
    }

    @Override
    boolean isApiRequest(HttpServletRequest request) {
        return getRequestApiVersion(request) != null
    }

    @Override
    boolean requireApi(HttpServletRequest request, HttpServletResponse response) {
        return requireApi(request, response, 1)
    }

    @Override
    boolean requireApi(HttpServletRequest request, HttpServletResponse response, int min) {
        if (!getRequestApiVersion(request)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND)
            return false
        }
        if (!requireVersion(request, response, min)) {
            return false
        }
        return true
    }

    @Override
    boolean requireVersion(HttpServletRequest request, HttpServletResponse response, int min) {
        def apiVersion = getRequestApiVersion(request)
        if (apiVersion == null) {
            renderErrorFormat(response, [
                status: HttpServletResponse.SC_BAD_REQUEST,
                code: 'api.error.api-version.unsupported',
                args: [0, request.forwardURI, "Minimum supported version: " + min]
            ])
            return false
        }
        if (apiVersion < min) {
            renderErrorFormat(response, [
                status: HttpServletResponse.SC_BAD_REQUEST,
                code: 'api.error.api-version.unsupported',
                args: [apiVersion, request.forwardURI, "Minimum supported version: " + min]
            ])
            return false
        }
        return true
    }

    @Override
    boolean parseJsonXmlWith(
        HttpServletRequest request,
        HttpServletResponse response,
        Map<String, Consumer<Object>> handlers
    ) {
        // Grails 7: Delegate to WebUtil which uses Jackson instead of broken request.JSON
        return rundeckWebUtil.parseJsonXmlWith(request, response, handlers)
    }

    @Override
    boolean requireRequestFormat(
        HttpServletRequest request,
        HttpServletResponse response,
        List<String> allowed
    ) {
        return requireRequestFormat(request, response, allowed, null)
    }

    @Override
    boolean requireRequestFormat(
        HttpServletRequest request,
        HttpServletResponse response,
        List<String> allowed,
        String responseFormat
    ) {
        def format = request.format ?: request.contentType
        if (allowed && format && !allowed.contains(format)) {
            renderErrorFormat(response, [
                status: HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                code: 'api.error.invalid.request',
                args: ["Format not allowed: " + format]
            ])
            return false
        }
        return true
    }
}
