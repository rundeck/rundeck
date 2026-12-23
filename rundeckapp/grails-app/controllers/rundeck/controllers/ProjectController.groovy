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

package rundeck.controllers

import com.dtolabs.rundeck.app.api.jobs.browse.ItemMeta
import com.dtolabs.rundeck.app.api.project.ProjectExport
import com.dtolabs.rundeck.app.support.ExecutionCleanerConfigImpl
import com.dtolabs.rundeck.app.support.ProjectArchiveExportRequest
import com.dtolabs.rundeck.app.support.ProjectArchiveParams
import com.dtolabs.rundeck.core.authorization.AuthContext
import com.dtolabs.rundeck.core.utils.ClientErrorMessages
import com.dtolabs.rundeck.core.authorization.Validation
import com.dtolabs.rundeck.core.common.FrameworkResource
import com.dtolabs.rundeck.core.common.IFramework
import com.dtolabs.rundeck.core.common.IRundeckProject
import com.dtolabs.rundeck.app.api.ApiVersions
import com.dtolabs.rundeck.core.config.Features
import com.dtolabs.rundeck.core.plugins.configuration.Validator
import grails.compiler.GrailsCompileStatic
import grails.converters.JSON
import groovy.transform.CompileStatic
import groovy.transform.PackageScope
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Put
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import io.swagger.v3.oas.annotations.tags.Tags
import org.rundeck.app.acl.AppACLContext
import org.rundeck.app.acl.ContextACLManager
import org.rundeck.app.api.model.ApiErrorResponse
import org.rundeck.core.auth.AuthConstants
import org.rundeck.core.auth.access.AuthActions
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.core.auth.web.RdAuthorizeApplicationType
import org.rundeck.core.auth.web.RdAuthorizeProject
import rundeck.services.ApiService
import rundeck.services.ArchiveOptions
import rundeck.services.ConfigurationService
import rundeck.services.ExecutionService
import rundeck.services.FrameworkService
import rundeck.services.PluginService
import rundeck.services.ProjectService
import rundeck.services.ProjectServiceException
import rundeck.services.ScheduledExecutionService
import rundeck.services.UploadSizeLimitService
import rundeck.services.UploadTooLargeException
import com.dtolabs.rundeck.util.JsonUtil
import rundeck.services.ConfigurationService
import rundeck.services.ExecutionService
import rundeck.services.FrameworkService
import rundeck.services.PluginService
import rundeck.services.ProjectService
import rundeck.services.ProjectServiceException
import rundeck.services.ScheduledExecutionService
import rundeck.services.asyncimport.AsyncImportService
import webhooks.component.project.WebhooksProjectComponent
import webhooks.exporter.WebhooksProjectExporter
import webhooks.importer.WebhooksProjectImporter

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.text.SimpleDateFormat
import org.apache.commons.fileupload.util.Streams
import org.springframework.web.multipart.MultipartHttpServletRequest
import org.springframework.web.multipart.MultipartFile

@Controller
class ProjectController extends ControllerBase{
    /**
     * The file uploaded under the given part name, or null when there is none.
     *
     * params first: on Grails 8 the request a controller holds is Spring Security's wrapper and
     * DispatcherServlet adds the multipart request around it afterwards, so an instanceof check on
     * the request is false for a real upload. The request is still consulted as a fallback, because
     * controller unit tests drive a mock request that genuinely is one and does not fill params.
     *
     * See .claude/rules/grails-multipart.md.
     */
    private MultipartFile uploadedFile(String name) {
        if (params[name] instanceof MultipartFile) {
            return (MultipartFile) params[name]
        }
        request instanceof MultipartHttpServletRequest ? ((MultipartHttpServletRequest) request).getFile(name) : null
    }

    /**
     * Whether this request is a file upload at all, regardless of which parts it carries.
     *
     * Separates "multipart, but the expected part is absent" -- which callers report as a missing
     * upload -- from "not an upload at all", which falls through to the form-encoded handling. The
     * instanceof that used to draw that line is always false on Grails 8, so the content type draws
     * it instead.
     *
     * The mock request in a controller unit test is always a MultipartHttpServletRequest and sets
     * no content type, so a bare instanceof would report every simulated form post as an upload;
     * it only counts when a part was actually added.
     *
     * See .claude/rules/grails-multipart.md.
     */
    /**
     * Fills in command object properties that come from a URL mapping variable rather than the query
     * string, and re-validates.
     *
     * On Grails 8 a command object is bound from the request. When the binder cannot reach the
     * GrailsWebRequest it falls back to the servlet parameter map, which carries only the query
     * string -- URL mapping variables such as `project` are simply absent, so the property binds as
     * null and the object fails its `nullable: false` constraint before the action does any work.
     * The caller sees `"project" parameter is required` for a request whose path clearly names one.
     *
     * Measured on a live instance, same endpoint, same content type, same wrapper chain:
     *
     *   failing: source(request) keys = [jobUuidOption]
     *   working: source(request) keys = [jobUuidOption, controller, project, action, api_version]
     *   both:    source(params)  keys = [project, action, jobUuidOption, controller, api_version]
     *
     * `params` is right either way, which is what this reads from. Type-checked before assignment:
     * a params value coerced into a String unchecked is its own class of bug -- see
     * .claude/rules/grails-multipart.md.
     */
    private void bindProjectFromParams(ProjectArchiveParams archiveParams) {
        if (archiveParams == null || archiveParams.project) {
            return
        }
        if (params.project instanceof String) {
            archiveParams.project = (String) params.project
            archiveParams.clearErrors()
            archiveParams.validate()
        }
    }

    private boolean isMultipartRequest() {
        if (request.contentType?.toLowerCase()?.startsWith('multipart/')) {
            return true
        }
        request instanceof MultipartHttpServletRequest &&
                ((MultipartHttpServletRequest) request).fileNames.hasNext()
    }

    FrameworkService frameworkService
    ProjectService projectService
    PluginService pluginService
    ContextACLManager<AppACLContext> aclFileManagerService
    ConfigurationService configurationService
    UploadSizeLimitService uploadSizeLimitService
    AsyncImportService asyncImportService

    def static allowedMethods = [
            apiProjectConfigKeyDelete:['DELETE'],
            apiProjectConfigKeyPut:['PUT'],
            apiProjectConfigPut:['PUT'],
            apiProjectFilePut:['PUT'],
            apiProjectFileDelete:['DELETE'],
            apiProjectCreate:['POST'],
            apiProjectDelete:['DELETE'],
            apiProjectImport: ['PUT'],
            apiProjectAcls:['GET','POST','PUT','DELETE'],
            importArchive: ['POST'],
            delete: ['POST'],
            apiProjectAsyncImportStatus: ['GET']
    ]

    def index () {
        return redirect(controller: 'menu', action: 'jobs')
    }

    @GrailsCompileStatic
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_EXPORT)
    public def export(ProjectArchiveParams archiveParams){
        if (archiveParams.hasErrors()) {
            flash.errors = archiveParams.errors
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }

        def authorizing = authorizingProject
        def project1 = authorizing.resource
        String project = project1.name

        ProjectArchiveExportRequest options = archiveParams.toArchiveOptions()
        //temp file
        File outfile
        try {
            outfile = projectService.exportProjectToFile(project1, frameworkService.getRundeckFramework(), null, options, authorizing.authContext)
        } catch (ProjectServiceException exc) {
            return renderErrorView(exc.message)
        }
        SimpleDateFormat dateFormater = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        def dateStamp = dateFormater.format(new Date());
        //output the file as an attachment
        response.setContentType("application/zip")
        response.setHeader("Content-Disposition", "attachment; filename=\"${project}-${dateStamp}.rdproject.jar\"")

        outfile.withInputStream {instream->
            Streams.copy(instream,response.outputStream,false)
        }
        outfile.delete()
    }
    /**
     * Async version of export, acquires a token and redirects to exportWait
     * @param archiveParams
     * @return
     */
    @GrailsCompileStatic
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_EXPORT)
    public def exportPrepare(ProjectArchiveParams archiveParams){
        if (archiveParams.hasErrors()) {
            flash.errors = archiveParams.errors
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }
        if (params.cancel) {
            return redirect(controller: 'menu', action: 'index', params: [project: params.project])
        }
        def authorizing = authorizingProject
        def project1 = authorizing.resource

        //request token

        archiveParams.cleanComponentOpts()
        //validate component input options
        def validations = projectService.validateAllProjectComponentExportOptions(archiveParams.exportOpts)
        if (validations.values().any { !it.valid }) {
            flash.validations = validations
            flash.componentValues = archiveParams.exportOpts
            flash.error = 'Some input was invalid'
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }

        ProjectArchiveExportRequest options = archiveParams.toArchiveOptions()
        def token = projectService.exportProjectToFileAsync(
                project1,
                frameworkService.getRundeckFramework(),
                authorizing.authContext.username,
                options,
                authorizing.authContext
            )
        return redirect(action:'exportWait',params: [token:token,project:archiveParams.project])
    }

    @GrailsCompileStatic
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_PROMOTE)
    public def exportInstancePrepare(ProjectArchiveParams archiveParams){
        def error = 0
        def msg = 'In order to export'
        if(!params.url){
            error++
            msg += ", Server URL"
        }
        if(!params.apitoken){
            error++
            msg += ", API Token"
        }
        if(!params.targetproject){

            msg += ", Target Project"
            error++
        }
        if (error>0) {
            if(error == 1){
                msg+=" is required."
            }else{
                msg+=" are required."
            }
            flash.error = msg
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }
        params.instance = params.url

        if(params.importWebhooks == 'true') {
            if (archiveParams.importComponents != null) {
                archiveParams.importComponents[WebhooksProjectComponent.COMPONENT_NAME] = true
            } else {
                archiveParams.importComponents = [(WebhooksProjectComponent.COMPONENT_NAME): true]
            }
            archiveParams.importOpts[WebhooksProjectComponent.COMPONENT_NAME][WebhooksProjectImporter.WHK_REGEN_AUTH_TOKENS] = (String) params.whkRegenAuthTokens
            archiveParams.importOpts[WebhooksProjectComponent.COMPONENT_NAME][WebhooksProjectImporter.WHK_REGEN_UUID] = (String) params.whkRegenUuid
        }

        if (archiveParams.hasErrors()) {
            flash.errors = archiveParams.errors
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }
        if (params.cancel) {
            return redirect(controller: 'menu', action: 'index', params: [project: params.project])
        }
        IFramework framework = frameworkService.getRundeckFramework()

        def authorizing = authorizingProject
        def project1 = authorizing.resource
        String project = project1.name


        archiveParams.cleanComponentOpts()
        //validate component input options
        def validations = projectService.validateAllProjectComponentExportOptions(archiveParams.exportOpts)
        if (validations.values().any { !it.valid }) {
            flash.validations=validations
            flash.componentValues=archiveParams.exportOpts
            flash.error='Some input was invalid'
            return redirect(controller: 'menu', action: 'projectExport', params: [project: params.project])
        }

        def token = projectService.exportProjectToInstanceAsync(
            project1,
            framework,
            authorizing.authContext.username,
            archiveParams,
            authorizing.authContext
        )
        return redirect(action: 'exportWait',
                        params: [
                            token: token,
                            project: archiveParams.project,
                            instance: params.instance,
                            iproject: archiveParams.targetproject]
        )
    }


    /**
     * poll for archive export process completion using a token, responds in html or json
     * @param token
     * @return
     */
    public def exportWait(){
        def token = params.token
        def instance = params.instance
        def iproject = params.iproject
        if (!token) {
            return withFormat {
                html {
                    request.errorMessage = 'token is required'
                    response.status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR
                    render(view: "/common/error", model: [:])
                }
                json {
                    render(contentType: 'application/json') {
                        delegate.'token' token
                        delegate.'errorMessage' 'token is required'
                    }
                }
            }
        }
        if(!projectService.hasPromise(session.user,token)){
            return withFormat{
                html{
                    request.errorCode = 'request.error.notfound.message'
                    request.errorArgs = ["Export Request Token", token]
                    response.status = HttpServletResponse.SC_NOT_FOUND
                    request.titleCode = 'request.error.notfound.title'
                    return render(view: "/common/error",model:[:])
                }

                json{
                    render(contentType:'application/json'){
                        delegate.'token' token
                        delegate.'notFound' true
                    }
                }
            }
        }
        if(projectService.promiseError(session.user,token)){
            def errorMessage="Project export request failed: "+projectService.promiseError(session.user,token).message
            return withFormat{
                html{
                    request.errorMessage = errorMessage
                    response.status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR
                    return render(view: "/common/error",model:[:])
                }
                json{
                    render(contentType:'application/json'){
                        delegate.'token' token
                        delegate.'errorMessage' errorMessage
                    }
                }
            }
        }
        if(instance){
            def result = projectService.promiseResult(session.user, token)
            if (result && !result.ok) {
                def errorList = []
                errorList.addAll(result.errors?:[])
                errorList.addAll(result.executionErrors?:[])
                errorList.addAll(result.aclErrors?:[])
                return withFormat{
                    html{
                        request.errors = errorList
                        response.status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR
                        return render(view: "/common/error",model:[:])
                    }
                    json{
                        render(contentType:'application/json'){
                            delegate.'token' token
                            delegate.'errors' errorList
                        }
                    }
                }
            }
        }
        File outfile = projectService.promiseReady(session.user,token)
        if(null!=outfile && params.download=='true'){
            SimpleDateFormat dateFormater = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
            Date date=projectService.promiseRequestStarted(session.user,token)
            def dateStamp = dateFormater.format(null!=date?date:new Date());
            //output the file as an attachment
            response.setContentType("application/zip")
            response.setHeader("Content-Disposition", "attachment; filename=\"${params.project}-${dateStamp}.rdproject.jar\"")

            try {
                outfile.withInputStream { instream ->
                    Streams.copy(instream, response.outputStream, false)
                }
            } catch (Exception e) {
                log.error("Failed to deliver project export file for ${params.project}", e)
                throw new ProjectServiceException("Failed to deliver export file: ${ClientErrorMessages.publicMessage(e)}", e)
            } finally {
                projectService.releasePromise(session.user, token)
            }
        }else {
            def percentage = projectService.promiseSummary(session.user, token).percent()

            return withFormat {
                html {
                    if(instance) {
                        render(view: "/menu/wait", model: [token   : token, ready: null != outfile, percentage: percentage,
                                                           instance: instance, iproject: iproject])
                    }else{
                        render(view: "/menu/wait", model: [token   : token, ready: null != outfile, percentage: percentage])
                    }
                }
                json {
                    render(contentType: 'application/json') {
                        delegate.'token' token
                        delegate.ready null != outfile
                        delegate.'percentage' percentage
                    }
                }
            }

        }
    }

//    @GrailsCompileStatic //TODO: change use of flash context vars
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_IMPORT)
    public def importArchive(ProjectArchiveParams archiveParams){
        withForm{
            if(archiveParams.hasErrors()){
                flash.errors=archiveParams.errors
                return redirect(controller: 'menu', action: 'projectImport', params: [project: params.project])
            }
            if (params.cancel) {

                return redirect(controller: 'menu', action: 'index', params: [project: params.project])
            }

            def authorizing = authorizingProject
            def projectObj = authorizing.resource
            String project = projectObj.name

            AuthContext appContext = authorizing.authContext
            //TODO: replace with authorizingResource access
            //verify acl create access requirement
            if (archiveParams.importACL &&
                    unauthorizedResponse(
                        rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                                appContext,
                                rundeckAuthContextProcessor.authResourceForProjectAcl(project),
                                [AuthConstants.ACTION_CREATE, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
                        ),
                        AuthConstants.ACTION_CREATE,
                        "ACL for Project",
                        project
                    )
            ) {
                return null
            }
            if (archiveParams.importConfig || archiveParams.importNodesSources || archiveParams.importScm) {
                authorizing.authorize(RundeckAccess.Project.APP_CONFIGURE)
            }
            //validate component input options
            archiveParams.cleanComponentOpts()
            def validations = projectService.validateAllProjectComponentImportOptions(archiveParams.importOpts)
            if (validations.values().any { !it.valid }) {
                flash.validations = validations
                flash.componentValues=archiveParams.importOpts
                flash.error='Some input was invalid'
                return redirect(controller: 'menu', action: 'projectImport', params: [project: params.project])
            }

            def project1 = frameworkService.getFrameworkProject(project)

            //uploaded file
            if (isMultipartRequest()) {
                MultipartFile file = uploadedFile('zipFile')
                if (!file || file.empty) {
                    flash.error = message(code:"no.file.was.uploaded")
                    return redirect(controller: 'menu', action: 'projectImport', params: [project: project])
                }

                try{
                    def result = projectService.importToProject(
                        project1,
                        frameworkService.getRundeckFramework(),
                        authorizing.authContext,
                        file.getInputStream(),
                        archiveParams
                    )


                if(result.success){
                    if(result.execerrors){
                        flash.message=message(code:"archive.jobs.imported.some.executions.could.not.be.imported")
                    }else{
                        flash.message=message(code:"archive.successfully.imported")
                    }
                }else{
                    flash.error=result.joberrors
                    flash.joberrors=result.joberrors
                }
                def warning = []
                if(result.execerrors){
                    warning.add(result.execerrors)
                }
                if(result.aclerrors){
                    warning.add(result.aclerrors)
                }
                if(result.scmerrors){
                    warning.add(result.scmerrors)
                }
                if(result.importerErrors) {
                    result.importerErrors.each { k, v ->
                        warning.addAll(v)
                    }
                }
                flash.warn=warning.join(",")
                }catch( Exception e ){
                    def hint = hintErrorCause(e)
                    flash.error="There were errors in the import process: [ ${e.getMessage()} ]"
                    if( hint.length() ){
                        flash.warn=hint
                    }
                }

                return redirect(controller: 'menu', action: 'projectImport', params: [project: project])
            }
        }.invalidToken {
            flash.error = g.message(code:'request.error.invalidtoken.message')
            return redirect(controller: 'menu', action: 'projectImport', params: [project: params.project])
        }
    }

    /**
     * Give a hint based on the error message in the exception thrown during the import
     *
     * @param Throwable - The exception thrown
     * @return String - null if is not supported yet, a message if it is.
     *
     * */
    @CompileStatic
    private String hintErrorCause(Throwable t){
        final SIZE_CONSTRAINT_VIOLATION_STRING = 'Data too long for column \'data\''
        final SIZE_CONSTRAINT_VIOLATION_MESSAGE = "Some of the imported content was too large, this may be caused by a node source definition or other components that exceeds the supported size."
        // Get root cause manually (Apache Commons Lang3 not available in Grails 7)
        Throwable rootCause = t
        while (rootCause.cause != null && rootCause.cause != rootCause) {
            rootCause = rootCause.cause
        }
        def cause = rootCause.message
        if( cause?.contains(SIZE_CONSTRAINT_VIOLATION_STRING) ){
            return SIZE_CONSTRAINT_VIOLATION_MESSAGE
        }
        return ''
    }

    @RdAuthorizeProject(RundeckAccess.General.AUTH_APP_DELETE)
    def delete (ProjectArchiveParams archiveParams){
        withForm{
            if (archiveParams.hasErrors()) {
                flash.errors = archiveParams.errors
                return redirect(controller: 'menu', action: 'projectDelete', params: [project: params.project])
            }

            def authorizing = authorizingProject
            def project1 = authorizing.resource
            String project = project1.name

            def result = projectService.deleteProject(
                project1,
                frameworkService.getRundeckFramework(),
                authorizing.authContext,
                authorizing.authContext.username
            )
            if (!result.success) {
                log.error("Failed to delete project: ${result.error}")
                flash.error = result.error
                return redirect(controller: 'menu', action: 'projectDelete', params: [project: project])
            }
            flash.message = 'Deleted project: ' + project
            return redirect(controller: 'menu', action: 'home')
        }.invalidToken {
            flash.error= g.message(code: 'request.error.invalidtoken.message')
            return redirect(controller: 'menu', action: 'projectDelete', params: [project: params.project])
        }
    }

    /**
     * Render project XML result using a builder
     * @param pject framework project object
     * @param delegate builder delegate for response
     * @param hasConfigAuth true if 'configure' action is allowed
     * @param vers api version requested
     */
    @PackageScope
    def renderApiProjectXml (IRundeckProject pject, delegate, hasConfigAuth=false, vers=1){
        Map data = basicProjectDetails(pject,vers)
        def pmap = [url: data.url]
        delegate.'project'(pmap) {
            name(data.name)
            description(data.description)
            if (vers >= ApiVersions.V33) {
                created(data.created)
            }
            if (vers >= ApiVersions.V26) {
                if (pject.hasProperty("project.label")) {
                    label(data.label)
                }
            }
            if (hasConfigAuth) {
                //include config data
                renderApiProjectConfigXml(pject,delegate)
            }
        }


    }
    /**
     * Render project config XML content using a builder
     * @param pject framework project object
     * @param delegate builder delegate for response
     */
    @PackageScope
    def renderApiProjectConfigXml (def pject, delegate){
        delegate.'config' {
            frameworkService.loadProjectProperties(pject).each { k, v ->
                delegate.'property'(key: k, value: v)
            }
        }
    }

    /**
     * Render project JSON result using a builder
     * @param pject framework project object
     * @param delegate builder delegate for response
     * @param hasConfigAuth true if 'configure' action is allowed
     * @param vers api version requested
     */
    @PackageScope
    def renderApiProjectJson (def pject, hasConfigAuth=false, vers=1){
        Map data=basicProjectDetails(pject,vers)
        Map json = [url: data.url, name: data.name, description: data.description]
        if(data.label){
            json.label = data.label
        }
        if(data.created){
            json.created = ExecutionService.ISO_8601_DATE_FORMAT.get().format(data.created)
        }
        if(hasConfigAuth){
            json.config = frameworkService.loadProjectProperties(pject)
        }
        json
    }

    private Map basicProjectDetails(def pject, def version) {
        def name = pject.name
        def retMap = [
                url:generateProjectApiUrl(pject.name),
                name: name,
                description: pject.getProjectProperties()?.get("project.description")?:''
        ]
        if(version>=ApiVersions.V26){
            retMap.label = pject.getProjectProperties()?.get("project.label")?:''
        }
        if(version>=ApiVersions.V33){
            def created = pject.getConfigCreatedTime()
            if(created){
                retMap.created = created?:''
            }
        }
        if(version>=ApiVersions.V47 && params.meta) {
            String meta = params.meta
            def authContext =
                    rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(session.subject, name)


            retMap.meta = projectService.loadProjectMetaItems(
                    name as String,
                    new HashSet<>(meta.split(',').toList()),
                    authContext
            )
        }

        retMap

    }

    /**
     * Generate absolute api URL for the project
     * @param projectName
     * @return
     */
    private String generateProjectApiUrl(String projectName) {
        g.createLink(absolute: true, uri: "/api/${ApiVersions.API_CURRENT_VERSION}/project/${projectName}")
    }

    @Get(uri = '/projects', produces = MediaType.APPLICATION_JSON)
    @Operation(
        method = 'GET',
        summary = 'List Projects',
        description = '''List the existing projects on the server.

Authorization required: `read` for each project resource. Only authorized projects will be included in the response.
''',
        tags = ['Project'],
        parameters = [
                @Parameter(
                        name = 'meta',
                        in = ParameterIn.QUERY,
                        description = 'Comma-separated list of metadata items to include, or "*" for all',
                        allowEmptyValue = false,
                        required = false,
                        schema = @Schema(implementation = String.class)
                ),
        ]
    )
    @ApiResponse(
        responseCode = '200',
        description = '''
*Since API version 26*: add the project `label` to the response

*Since API version 33*: add the project `created` date to the response. This is based on the creation of the 
`project.properties` file in the file system or in the DB storage.

*Since API version 47*: add the project `metadata` to the response. To retrieve this information, use the query param meta
(Comma-separated list of metadata items to include, or "*" for all (default)).''',
        content = @Content(
            mediaType = MediaType.APPLICATION_JSON,
            array = @ArraySchema(schema = @Schema(type = 'object')),
            examples = [
                @ExampleObject(
                    name = 'projects-list',
                    description = 'List of projects',
                    value = '''[
    {
        "name":"...",
        "description":"...",
        "url":"..."
    }
]'''
                )
            ]
        )
    )
    /**
     * API: /api/11/projects
     */

    def apiProjectList(){
        if (!apiService.requireApi(request, response)) {
            return
        }
        def projlist = frameworkService.projects(systemAuthContext)
        def controller = this
        withFormat{
            '*' {
                List details = []
                projlist.sort { a, b -> a.name <=> b.name }.each { pject ->
                    //don't include config data
                    details.add(basicProjectDetails(pject,request.api_version))
                }

                render details as JSON
            }
            if(controller.isAllowXml()) {
                xml {
                    apiService.renderSuccessXml(request, response) {
                        delegate.'projects'(count: projlist.size()) {
                            projlist.sort { a, b -> a.name <=> b.name }.each { pject ->
                                //don't include config data
                                renderApiProjectXml(pject, delegate, false, request.api_version)
                            }
                        }
                    }
                }
            }
        }

    }

    /**
     * API: /api/11/project/NAME
     */
    @Get('/project/{project}')
    @Operation(
            method = "GET",
            summary = "Get a project",
            description = """Get information about a project.
The reponse in XML or JSON format is determined by the Accept request header.

Authorization required: `read` access for `project` resource type to get basic project details and `configure` access to get all properties config or `admin` or `app_admin` access for `user` resource type.""",
            parameters = @Parameter(
                    name = 'project',
                    in = ParameterIn.PATH,
                    description = 'Project Name',
                    allowEmptyValue = false,
                    required = true,
                    schema = @Schema(implementation = String.class)
            )
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema=@Schema(type='object'),
                    examples = [
                        @ExampleObject(
                            name = 'project-details',
                            description = 'Project details response',
                            value = '{"description": "",  "name": "PROJECT_NAME",  "url": "http://server:4440/api/11/project/PROJECT_NAME", "config": {  }}'
                        )
                    ]
            )
    )
    @RdAuthorizeProject(RundeckAccess.General.AUTH_APP_READ)
    def apiProjectGet() {
        if (!apiService.requireApi(request, response)) {
            return
        }
        def configAuth = authorizingProject.isAuthorized(RundeckAccess.Project.APP_CONFIGURE)
        def pject = authorizingProject.resource
        def controller = this
        withFormat {
            '*' {
                render renderApiProjectJson(pject, configAuth, request.api_version) as JSON
            }
            if(controller.isAllowXml()) {
                xml {

                    apiService.renderSuccessXml(request, response) {
                        renderApiProjectXml(pject, delegate, configAuth, request.api_version)
                    }
                }
            }
        }
    }

    @Post(uri = '/projects', produces = MediaType.APPLICATION_JSON)
    @Operation(
        method = 'POST',
        summary = 'Create a Project',
        description = '''Create a new project.

Authorization required: `create` for resource type `project`
''',
        tags = ['Project'],
        requestBody = @RequestBody(
            description='Project Create contains a name, and configuration values',
            content = @Content(
                mediaType = MediaType.APPLICATION_JSON,
                schema=@Schema(type='object'),
                examples=[
                    @ExampleObject(
                        name='create-project-example',
                        description='Create a new project with configuration',
                        value='''{ "name": "myproject", "config": { "propname":"propvalue" } }'''
                    )
                ]
            )
        )
    )
    @ApiResponse(
        responseCode = '200',
        description = '''
*Since API version 26*: add the project `label` to the response

*Since API version 33*: add the project `created` date to the response. This is based on the creation of the 
`project.properties` file in the file system or in the DB storage.''',
        content = @Content(
            mediaType = MediaType.APPLICATION_JSON,
            schema = @Schema(type = 'object'),
            examples = [
                @ExampleObject(
                    name = 'project-created',
                    description = 'Project created response',
                    value = '''{
  "description": "",
  "name": "NAME",
  "url": "http://server:4440/api/11/project/NAME",
  "config": {  }
}'''
                )
            ]
        )
    )
    @RdAuthorizeApplicationType(
        type = AuthConstants.TYPE_PROJECT,
        access = RundeckAccess.General.AUTH_APP_CREATE
    )
    def apiProjectCreate() {
        if (!apiService.requireApi(request, response)) {
            return
        }
        //allow Accept: header, but default to the request format

        def respFormat = apiService.extractResponseFormat(request,response, responseFormats,'json')

        def project = null
        def description = null
        Map config = null
        //parse request format
        String errormsg=''
        def succeeded = apiService.parseJsonXmlWith(request,response, [
                xml: { xml ->
                    project = xml?.name[0]?.text()
                    description = xml?.description[0]?.text()
                    config = [:]
                    xml?.config?.property?.each {
                        config[it.'@key'.text()] = it.'@value'.text()
                    }
                },
                json: { json ->
                    def errors = JsonUtil.validateJson(json,[
                            '!name':String,
                            description:String,
                            config:Map
                    ])
                    if (errors) {
                        errormsg += errors.join("; ")
                        return
                    }
                    project = JsonUtil.jsonNull(json?.name)?.toString()
                    description = JsonUtil.jsonNull(json?.description)?.toString()
                    config = JsonUtil.jsonNull(json?.config)
                }
        ])
        if(!succeeded){
            return
        }
        if (errormsg) {
            apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    code: "api.error.invalid.request",
                    args: [errormsg],
                    format: respFormat
            ])
            return
        }
        if( description){
            if(config && !config['project.description']){
                config['project.description']=description
            }else if(!config){
                config=[('project.description'):description]
            }
        }

        if (!project) {
            return apiService.renderErrorFormat(response,
                    [
                            status: HttpServletResponse.SC_BAD_REQUEST,
                            code: "api.error.invalid.request",
                            args: ["Project 'name' is required"],
                            format: respFormat
                    ])
        } else if (!(project =~ FrameworkResource.VALID_RESOURCE_NAME_REGEX)) {
            return apiService.renderErrorFormat(response,
                    [
                            status: HttpServletResponse.SC_BAD_REQUEST,
                            code: "project.name.can.only.contain.these.characters",
                            args: [],
                            format: respFormat
                    ])
        }
        def disabled = frameworkService.isFrameworkProjectDisabled(project)
        if (disabled) {
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_CONFLICT,
                    code: 'api.error.project.disabled',
                    args: [project],
                    format: respFormat
            ])
        }
        def exists = frameworkService.existsFrameworkProject(project)
        if (exists) {
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_CONFLICT,
                    code: 'api.error.item.alreadyexists',
                    args: ['project', project],
                    format: respFormat
            ])
        }
        def proj
        def errors
        (proj,errors)=frameworkService.createFrameworkProject(project,new Properties(config))
        if(errors){
            return apiService.renderErrorFormat(response,[status:HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    message: errors.join('; '),format: respFormat])
        } else {
            String propsPrefix = "project.execution.history.cleanup"
            def cleanerEnabled = config && ["true", true].contains(config["${propsPrefix}.enabled"])
            if (cleanerEnabled) {
                frameworkService.scheduleCleanerExecutions(
                    project,
                    ExecutionCleanerConfigImpl.build {
                        enabled(cleanerEnabled)
                        maxDaysToKeep(
                            FrameworkService.tryParseInt(config["${propsPrefix}.retention.days"]).orElse(-1)
                        )
                        minimumExecutionToKeep(
                            FrameworkService.tryParseInt(config["${propsPrefix}.retention.minimum"]).orElse(0)
                        )
                        executionsToKeepPerJob(
                            FrameworkService.tryParseInt(config["${propsPrefix}.retention.perJob"]).orElse(0)
                        )
                        maximumDeletionSize(
                            FrameworkService.tryParseInt(config["${propsPrefix}.batch"]).orElse(500)
                        )
                        cronExpression(config["${propsPrefix}.schedule"])
                    }
                )
            }
        }
        switch(respFormat) {
            case 'xml':
                if(isAllowXml()) {
                    apiService.renderSuccessXml(HttpServletResponse.SC_CREATED, request, response) {
                        renderApiProjectXml(proj, delegate, true, request.api_version)
                    }
                    break
                }
            case 'json':
                response.status = HttpServletResponse.SC_CREATED
                render renderApiProjectJson(proj, true, request.api_version) as JSON
                break
        }
    }

    /**
     * API: /api/11/project/NAME
     */
    @Delete('/project/{project}')
    @Operation(
            method = "Delete",
            summary = "Delete a project",
            description = """Delete an existing project on the server.  The action cannot be undone.

Authorization required: `delete` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'deferred',
                            in = ParameterIn.QUERY,
                            description = 'Deferred Delete. Since: v45',
                            allowEmptyValue = false,
                            required = false,
                            schema = @Schema(implementation = Boolean.class)
                    )]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "204",
            description = "No content"
    )
    @ApiResponse(
            responseCode = "400",
            description = "Project details",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )

    @RdAuthorizeProject(RundeckAccess.General.AUTH_APP_DELETE)
    def apiProjectDelete(){
        if (!apiService.requireApi(request, response)) {
            return
        }
        def authorizing = authorizingProject
        def project1 = authorizing.resource

        Boolean deferred = false

        if (request.api_version >= ApiVersions.V45) {
            deferred = params.getBoolean("deferred",
                    configurationService.getBoolean("projectService.deferredProjectDelete", true))
        }

        ProjectService.DeleteResponse result = projectService.deleteProject(
            project1,
            frameworkService.getRundeckFramework(),
            authorizing.authContext,
            authorizing.authContext.username,
            deferred
        )
        if (!result.success) {
            return apiService.renderErrorFormat(
                response,
                new HashMap<>(
                    [
                        status : HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        code   : "api.error.unknown",
                        message: result.error,
                    ]
                )
            )
        }
        //success
        render(status:  HttpServletResponse.SC_NO_CONTENT)
    }
    /**
     * support project/NAME/config and project/NAME/acl endpoints: validate project and appropriate authorization,
     * return null if invalid and a response has already been sent.
     * @param actions auth actions
     * @return FrameworkProject for the project
     */
    private IRundeckProject validateProjectConfigApiRequest(AuthActions actions = RundeckAccess.Project.APP_CONFIGURE){
        if (!apiService.requireApi(request, response)) {
            return null
        }
        return authorizingProject.access(actions)
    }
    /**
     * support project/NAME/config and project/NAME/acl endpoints: validate project and appropriate authorization,
     * return null if invalid and a response has already been sent.
     * @param action action to require
     * @return FrameworkProject for the project
     */
    private def validateProjectAclApiRequest(String action){
        if (!apiService.requireApi(request, response)) {
            return
        }
        String project = params.project
        if (!project) {
            apiService.renderErrorFormat(response,
                    [
                            status: HttpServletResponse.SC_BAD_REQUEST,
                            code: "api.error.parameter.required",
                            args: ['project']
                    ])
            return null
        }
        if (!frameworkService.existsFrameworkProject(project)) {
            apiService.renderErrorFormat(response,
                    [
                            status: HttpServletResponse.SC_NOT_FOUND,
                            code: "api.error.item.doesnotexist",
                            args: ['Project', project]
                    ])
            return null
        }
        AuthContext authContext = rundeckAuthContextProcessor.getAuthContextForSubject(session.subject)

        if (!rundeckAuthContextProcessor.authorizeApplicationResourceAny(authContext,
                rundeckAuthContextProcessor.authResourceForProjectAcl(project),
                [action, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN])) {
            apiService.renderErrorFormat(response,
                    [
                            status: HttpServletResponse.SC_FORBIDDEN,
                            code: "api.error.item.unauthorized",
                            args: [action, "ACL for Project", project]
                    ])
            return null
        }
        return frameworkService.getFrameworkProject(project)
    }

    @Get('/project/{project}/config')
    @Operation(
            method = "GET",
            summary = "Get a project config",
            description = """Retrieve the project configuration data.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = @Parameter(
                    name = 'project',
                    in = ParameterIn.PATH,
                    description = 'Project Name',
                    allowEmptyValue = false,
                    required = true,
                    schema = @Schema(implementation = String.class)
            )
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
    responseCode = "200",
    description = "Project configuration retrieved successfully",
    content = @Content(
        mediaType = MediaType.APPLICATION_JSON,
        schema = @Schema(type = 'object', additionalProperties = Schema.AdditionalPropertiesValue.TRUE),
        examples = [
            @ExampleObject(
                name = "projectConfig",
                description = "Example project configuration",
                value = '''{
            "project.description": "My Project Description",
            "project.label": "My Project",
            "project.disable.executions": "false",
            "project.disable.schedule": "false",
            "project.execution.history.cleanup.enabled": "true",
            "project.execution.history.cleanup.retention.days": "60",
            "project.execution.history.cleanup.retention.minimum": "50",
            "project.execution.history.cleanup.retention.perJob": "0",
            "project.execution.history.cleanup.batch": "500",
            "project.execution.history.cleanup.schedule": "0 0 0 1/1 * ? *",
            "project.jobs.gui.groupExpandLevel": "1",
            "resources.source.1.type": "file",
            "resources.source.1.config.file": "/var/rundeck/projects/myproject/etc/resources.xml",
            "resources.source.1.config.generateFileAutomatically": "true",
            "resources.source.1.config.includeServerNode": "true",
            "service.NodeExecutor.default.provider": "jsch-ssh",
            "service.FileCopier.default.provider": "jsch-scp"
            }'''
            )
        ]
        )
    )
    @GrailsCompileStatic
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_CONFIGURE)
    def apiProjectConfigGet(){
        if (!apiService.requireApi(request, response)) {
            return
        }
        def proj = authorizingProject.resource
        //render project config only


        def allowedFormats = ['json', 'text']
        if (allowXml) {
            allowedFormats << 'xml'
        }
        def respFormat = apiService.extractResponseFormat(request, response, allowedFormats, 'json')
        respondProjectConfig(respFormat, proj)
    }

    @CompileStatic
    @PackageScope
    void respondProjectConfig(String respFormat, IRundeckProject proj) {
        if (respFormat=='text') {

            response.setContentType("text/plain")
            def props = proj.getProjectProperties() as Properties
            props.store(response.outputStream, request.forwardURI)
            flush(response)
        }else if( isAllowXml() && respFormat=='xml'){

            apiService.renderSuccessXml(request, response) {
                renderApiProjectConfigXml(proj, delegate)
            }
        }else{
            def config=frameworkService.loadProjectProperties(proj)
            render(config as JSON)
        }
    }

    /**
     * /api/14/project/NAME/acl/* endpoint
     */
    @Get('/project/{project}/acl/{path}')
    @Operation(
            method = "GET",
            summary = "Get ACL Policy file for a project.",
            description = """Retrieve the YAML text of the ACL Policy file for a project. 
If YAML or text content is requested, the contents will be returned directly. Otherwise if XML or JSON is requested, the YAML text will be wrapped within that format.

Authorization required: `read` access for `Project ACL` resource type or `admin` or `app_admin` access for `user` resource type.
Since: v14""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'path',
                            in = ParameterIn.PATH,
                            description = 'Path to the Acl policy file',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="ACL")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='string'),
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_YAML,
                            schema=@Schema(type='object'),
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            examples = [
                                @ExampleObject(
                                    name = 'acl-contents',
                                    description = 'ACL policy contents',
                                    value = '''{
  "contents": "description: \\"my policy\\"\\ncontext:\\n  application: rundeck\\nfor:\\n  project:\\n    - allow: read\\nby:\\n  group: build"
}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    protected def apiProjectAclsGet_docs(){}

    @Post('/project/{project}/acl/{path}')
    @Operation(
            method = "POST",
            summary = "Update a Project ACL Policy",
            description = """Use `POST` to create a policy.
If the Content-Type is `application/yaml` or `text/plain`, then the request body is the ACL policy contents directly. 
Otherwise if XML or JSON is requested, the YAML text will be wrapped within that format.

Authorization required: `create` access for `Project ACL` resource type or `admin` or `app_admin` access for `user` resource type.
Since: v14""",
            tags = ['ACL'],
            requestBody = @RequestBody(
                    content = [
                            @Content(
                                    mediaType = MediaType.TEXT_PLAIN,
                                    schema = @Schema(implementation = String.class),
                                    examples = [
                                        @ExampleObject(
                                            name = 'project-acl-yaml-example',
                                            description = 'Project ACL policy in YAML format',
                                            value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                        )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.APPLICATION_YAML,
                                    schema=@Schema(type='object'),
                                    examples = [
                                        @ExampleObject(
                                            name = 'project-acl-yaml-content-example',
                                            description = 'Project ACL policy as YAML',
                                            value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                        )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.APPLICATION_JSON,
                                    schema=@Schema(type='object'),
                                    examples = [
                                        @ExampleObject(
                                            name = 'project-acl-json-example',
                                            description = 'Project ACL policy as JSON with embedded YAML',
                                            value = '''{
  "contents": "description: \\"my policy\\"\\ncontext:\\n  application: rundeck\\nfor:\\n  project:\\n    - allow: read\\nby:\\n  group: build"
}'''
                                        )
                                    ]
                            )
                    ]
            ),
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'path',
                            in = ParameterIn.PATH,
                            description = 'Path to the ACL Policy',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @ApiResponse(
            responseCode = "201",
            description = "ACL policy created",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema = @Schema(type = 'string'),
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_YAML,
                            schema = @Schema(type = 'object'),
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(type = 'object'),
                            examples = [
                                @ExampleObject(
                                    name = 'acl-contents',
                                    description = 'ACL policy contents',
                                    value = '''{
  "contents": "description: \\"my policy\\"\\ncontext:\\n  application: rundeck\\nfor:\\n  project:\\n    - allow: read\\nby:\\n  group: build"
}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "201",
            description = "ACL policy created",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(type = 'object')
            )
    )
    @ApiResponse(
            responseCode = "409",
            description = "Conflict if already exists",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request if validation failure",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    protected def apiProjectAclsPost_docs(){}

    @Put('/project/{project}/acl/{path}')
    @Operation(
            method = "PUT",
            summary = "Update a Project ACL Policy",
            description = """Use `PUT` to update a policy.
If the Content-Type is `application/yaml` or `text/plain`, then the request body is the ACL policy contents directly. 
Otherwise if XML or JSON is requested, the YAML text will be wrapped within that format.

Authorization required: `update` access for `Project ACL` resource type or `admin` or `app_admin` access for `user` resource type.
Since: v14""",
            tags = ['ACL'],
            requestBody = @RequestBody(
                    content = [
                            @Content(
                                    mediaType = MediaType.TEXT_PLAIN,
                                    schema = @Schema(type = 'string'),
                                    examples = [
                                        @ExampleObject(
                                            name = 'update-project-acl-yaml-example',
                                            description = 'Update project ACL policy in YAML format',
                                            value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                        )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.APPLICATION_YAML,
                                    schema = @Schema(type = 'string'),
                                    examples = [
                                        @ExampleObject(
                                            name = 'update-project-acl-yaml-content-example',
                                            description = 'Update project ACL policy as YAML',
                                            value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                        )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.APPLICATION_JSON,
                                    schema = @Schema(type = 'object'),
                                    examples = [
                                        @ExampleObject(
                                            name = 'update-project-acl-json-example',
                                            description = 'Update project ACL policy as JSON with embedded YAML',
                                            value = '''{
  "contents": "description: \\"my policy\\"\\ncontext:\\n  application: rundeck\\nfor:\\n  project:\\n    - allow: read\\nby:\\n  group: build"
}'''
                                        )
                                    ]
                            )
                    ]
            ),
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'path',
                            in = ParameterIn.PATH,
                            description = 'Path to the ACL Policy',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "ACL Policy updated",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_YAML,
                            examples = [
                                @ExampleObject(
                                    name = 'acl-policy',
                                    description = 'ACL policy document',
                                    value = '''description: "my policy"
context:
  application: rundeck
for:
  project:
    - allow: read
by:
  group: build'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            examples = [
                                @ExampleObject(
                                    name = 'acl-contents',
                                    description = 'ACL policy contents',
                                    value = '''{
  "contents": "description: \\"my policy\\"\\ncontext:\\n  application: rundeck\\nfor:\\n  project:\\n    - allow: read\\nby:\\n  group: build"
}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    protected def apiProjectAclsPut_docs(){}

    @Delete('/project/{project}/acl/{path}')
    @Operation(
            method = "DELETE",
            summary = "Delete an ACL policy file.",
            description = """Delete a project ACL policy file.

Authorization required: `delete` access for `Project ACL` resource type or `admin` or `app_admin` access for `user` resource type.
Since: v14""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'path',
                            in = ParameterIn.PATH,
                            description = 'Path to the ACL policy',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="ACL")
            ]
    )
    @ApiResponse(
            responseCode = "204",
            description = "No content"
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    protected def apiProjectAclsDelete_docs(){}

    def apiProjectAcls() {
        if (!apiService.requireApi(request, response)) {
            return
        }

        def project = validateProjectAclApiRequest(ApiService.HTTP_METHOD_ACTIONS[request.method])
        if (!project) {
            return
        }
        if(params.path && !(params.path ==~ /^[^\/]+.aclpolicy$/ )){
            def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','text'],request.format)
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    code: 'api.error.parameter.invalid',
                    args:[params.path,'path','Must refer to a file ending in .aclpolicy'],
                    format:respFormat
            ])
        }
        String projectFilePath = params.path.toString()
        switch (request.method) {
            case 'POST':
            case 'PUT':
                apiProjectAclsPutResource(project, projectFilePath, request.method == 'POST')
                break
            case 'GET':
                if(projectFilePath){
                    apiProjectAclsGetResource(project, projectFilePath)
                }else{
                    apiProjectAclsGetListing(project)
                }
                break
            case 'DELETE':
                apiProjectAclsDeleteResource(project, projectFilePath)
                break
        }
    }

    /**
     * Create or update resource  for the specified project path
     * @param project project
     * @param projectFilePath path for the project file
     * @param create if true, attempt to create, if false update existing
     * @return
     */
    /**
     * @param respFormat response format
     * @return 413 response for an Access Control upload over the configured limit
     */
    private def renderAclUploadTooLarge(String respFormat) {
        Map<String, Object> error = UploadSizeLimitService.tooLargeError(
                UploadSizeLimitService.resolveAclMaxSizeLabel(uploadSizeLimitService)
        )
        error.format = respFormat
        return apiService.renderErrorFormat(response, error)
    }

    private def apiProjectAclsPutResource(IRundeckProject project, String projectFilePath, boolean create) {
        def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','yaml','text'],request.format)
        def exists = aclFileManagerService.existsPolicyFile(AppACLContext.project(project.name), projectFilePath)
        if(create && exists) {
            //conflict
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_CONFLICT,
                    code  : 'api.error.item.alreadyexists',
                    args  : ['Project ACL Policy File', params.path + ' for project ' + project.name],
                    format: respFormat
            ]
            )
        }else if(!create && !exists){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code  : 'api.error.item.doesnotexist',
                    args  : ['Project ACL Policy File', params.path + ' for project ' + project.name],
                    format: respFormat
            ]
            )
        }

        def error = null
        String text = null
        long maxBytes = UploadSizeLimitService.resolveAclMaxBytes(uploadSizeLimitService)
        if (UploadSizeLimitService.declaredLengthExceeds(request.getContentLengthLong(), maxBytes)) {
            return renderAclUploadTooLarge(respFormat)
        }
        if (request.format in ['yaml','text']) {
            try {
                text = UploadSizeLimitService.readText(request, maxBytes)
            } catch (UploadTooLargeException ignored) {
                return renderAclUploadTooLarge(respFormat)
            } catch (Throwable e) {
                log.error("Failed to read project ACL request body", e)
                error = ClientErrorMessages.publicMessage(e)
            }
        }else{
            def bounded
            try {
                bounded = UploadSizeLimitService.boundedRequest(request, maxBytes)
            } catch (UploadTooLargeException ignored) {
                return renderAclUploadTooLarge(respFormat)
            }
            def succeeded = apiService.parseJsonXmlWith(bounded,response,[
                    xml:{xml->
                        if(xml?.name()=='contents'){
                            text=xml?.text()
                        }else{
                            text = xml?.contents[0]?.text()
                        }
                    },
                    json:{json->
                        text = json?.contents
                    }
            ])
            if(!succeeded){
                error= "unexpected format: ${request.format}"
                return
            }
        }
        if(error){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    message: error,
                    format: respFormat
            ])
        }

        if(!text){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    message: "No content",
                    format: respFormat
            ])
        }
        if (UploadSizeLimitService.textExceeds(text, maxBytes)) {
            return renderAclUploadTooLarge(respFormat)
        }

        //validate input
        Validation validation = aclFileManagerService.validateYamlPolicy(AppACLContext.project(project.name), params.path, text)
        if(!validation.valid){
            response.status = HttpServletResponse.SC_BAD_REQUEST
            return withFormat{
                def j={
                    render apiService.renderJsonAclpolicyValidation(validation) as JSON
                }
                json j
                xml{
                    render(contentType: 'application/xml'){
                        apiService.renderXmlAclpolicyValidation(validation,delegate)
                    }
                }
                '*' j
            }
        }

        aclFileManagerService.storePolicyFileContents(AppACLContext.project(project.name), projectFilePath, text)

        response.status=create ? HttpServletResponse.SC_CREATED : HttpServletResponse.SC_OK
        if(respFormat in ['yaml','text']){
            //write directly
            response.setContentType(respFormat=='yaml'?"application/yaml":'text/plain')
            aclFileManagerService.
                loadPolicyFileContents(AppACLContext.project(project.name), projectFilePath, response.outputStream)
            flush(response)
        }else{
            def baos=new ByteArrayOutputStream()
            aclFileManagerService.loadPolicyFileContents(AppACLContext.project(project.name), projectFilePath, baos)
            def controller = this
            withFormat {
                '*' {
                    def content = [contents: baos.toString()]
                    render content as JSON
                }
                if (controller.isAllowXml()) {
                    xml {
                        render(contentType: 'application/xml') {
                            apiService.renderWrappedFileContentsXml(baos.toString(), respFormat, delegate)
                        }

                    }
                }
            }
        }
    }



    private def renderProjectAclHref(String project,String path) {
        createLink(absolute: true, uri: "/api/${ApiVersions.API_CURRENT_VERSION}/project/$project/acl/$path")
    }

    /**
     * Get resource  for the specified project path
     * @param project project
     * @param projectFilePath path for the project file
     * @return
     */
    private def apiProjectAclsGetResource(IRundeckProject project,String projectFilePath) {
        def respFormat = apiService.extractResponseFormat(request, response, ['yaml','xml','json','text','all'],response.format?:'json')
        if(aclFileManagerService.existsPolicyFile(AppACLContext.project(project.name),projectFilePath)){
            if(respFormat in ['yaml','text']){
                //write directly
                response.setContentType(respFormat=='yaml'?"application/yaml":'text/plain')
                aclFileManagerService.loadPolicyFileContents(AppACLContext.project(project.name),projectFilePath, response.outputStream)
                flush(response)
            }else if(respFormat in ['json','xml','all'] ){
                //render as json/xml with contents as string
                def baos=new ByteArrayOutputStream()
                aclFileManagerService.loadPolicyFileContents(AppACLContext.project(project.name),projectFilePath, baos)
                def controller = this
                withFormat {
                    '*' {
                        def content = [contents: baos.toString()]
                        render content as JSON
                    }
                    if (controller.isAllowXml()) {
                        xml {
                            render(contentType: 'application/xml') {
                                apiService.renderWrappedFileContentsXml(baos.toString(), 'xml', delegate)
                            }

                        }
                    }
                }
            }else{
                apiService.renderErrorFormat(response,[
                        status:HttpServletResponse.SC_NOT_ACCEPTABLE,
                        code:'api.error.resource.format.unsupported',
                        args:[respFormat]
                ])
            }
        }else{

            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['resource',params.path],
                    format: respFormat
            ])
        }

    }
    /**
     * Get acls listing for the specified project
     * @param project project
     * @return
     */
    private def apiProjectAclsGetListing(IRundeckProject project) {
        //list aclpolicy files in the dir
        def projectName = project.name
        def list = aclFileManagerService.listStoredPolicyFiles(AppACLContext.project(projectName))
        def controller = this
        withFormat {
            '*' {
                render apiService.jsonRenderDirlist(
                            '',
                            {p->p},
                            {p->renderProjectAclHref(projectName,p)},
                            list
                    ) as JSON
            }
            if (controller.isAllowXml()) {
                xml {
                    render(contentType: 'application/xml') {
                        apiService.xmlRenderDirList(
                                '',
                                { p -> p },
                                { p -> renderProjectAclHref(projectName, p) },
                                list,
                                delegate
                        )
                    }

                }
            }
        }
    }
    /**
     * Delete ACL resource
     * @param project project
     * @param projectFilePath file
     * @return
     */
    private def apiProjectAclsDeleteResource(IRundeckProject project,projectFilePath) {
        def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','text'],request.format)
        def exists = aclFileManagerService.existsPolicyFile(AppACLContext.project(project.name),projectFilePath)
        if(!exists){

            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code  : 'api.error.item.doesnotexist',
                    args  : ['Project ACL Policy File', params.path + ' for project ' + project.name],
                    format: respFormat
            ])
        }
        boolean done=aclFileManagerService.deletePolicyFile(AppACLContext.project(project.name),projectFilePath)
        if(!done){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_CONFLICT,
                    message: "error",
                    format: respFormat
            ])
        }
        render(status: HttpServletResponse.SC_NO_CONTENT)
    }

    @Put('/project/{project}/{filename}')
    @Operation(
            method = "PUT",
            summary = "To create or modify the `readme.md` and `motd.md` contents",
            description = """Create or modify the `readme.md` and `motd.md` files, which are Markdown formatted and displayed in the Project listing page.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            requestBody = @RequestBody(
                    content = [
                            @Content(
                                    mediaType = MediaType.APPLICATION_JSON,
                                    schema=@Schema(type='object'),
                                    examples = [
                                            @ExampleObject('''{"contents":"The readme contents"}''')
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.TEXT_PLAIN,
                                    schema=@Schema(type='string'),
                                    examples = [
                                            @ExampleObject('''The readme contents''')
                                    ]
                            )
                    ]
            ),
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'filename',
                            in = ParameterIn.PATH,
                            description = '`readme.md` and `motd.md` file name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='string'),
                            examples = [
                                @ExampleObject(
                                    name = 'readme-text',
                                    description = 'Readme text content',
                                    value = '''The readme contents'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                @ExampleObject(
                                    name = 'readme-json',
                                    description = 'Readme JSON content',
                                    value = '''{"contents":"The readme contents"}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    def apiProjectFilePut() {
        if (!apiService.requireApi(request, response)) {
            return
        }
        def project = validateProjectConfigApiRequest()
        if (!project) {
            return
        }
        def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','text'],request.format)
        if(!(params.filename in ['readme.md','motd.md'])){

            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['resource',params.filename],
                    format:respFormat
            ])
        }

        def error = null
        String text = null
        if (request.format in ['text']) {
            try {
                text = request.inputStream.text
            } catch (Throwable e) {
                log.error("Failed to read project file request body", e)
                error = ClientErrorMessages.publicMessage(e)
            }
        }else{
            def succeeded = apiService.parseJsonXmlWith(request,response,[
                    xml:{xml->
                        if(xml?.name()=='contents'){
                            text=xml?.text()
                        }else{
                            text = xml?.contents[0]?.text()
                        }
                    },
                    json:{json->
                        text = json?.contents
                    }
            ])
            if(!succeeded){
                error= "unexpected format: ${request.format}"
            }
        }
        if(error){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    message: error,
                    format: respFormat
            ])
        }

        if(!text){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    message: "No content",
                    format: respFormat
            ])
        }

        project.storeFileResource(params.filename,new ByteArrayInputStream(text.bytes))

        if(respFormat in ['text']){
            //write directly
            response.setContentType("text/plain")
            project.loadFileResource(params.filename,response.outputStream)
            flush(response)
        }else{

            def baos=new ByteArrayOutputStream()
            project.loadFileResource(params.filename,baos)
            renderProjectFile(baos.toString(),request,response, respFormat)
        }
    }

    private def renderProjectFile(
            String contentString,
            HttpServletRequest request,
            HttpServletResponse response,
            String respFormat
    )
    {
        if (respFormat == 'xml' && allowXml) {
            apiService.renderSuccessXml(request, response) {
                delegate.'contents' {
                    mkp.yieldUnescaped("<![CDATA[" + contentString.replaceAll(']]>', ']]]]><![CDATA[>') + "]]>")
                }
            }
        } else {
            def jsonContent = [contents: contentString]
            render jsonContent as JSON
        }
    }

    @Get('/project/{project}/{filename}')
    @Operation(
            method = "GET",
            summary = "Get `readme.md` and `motd.md`",
            description = """Retrieve the `readme.md` and `motd.md` files, which are Markdown formatted and displayed in the Project listing page.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'filename',
                            in = ParameterIn.PATH,
                            description = '`readme.md` or `motd.md` file name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='string'),
                            examples = [
                                @ExampleObject(
                                    name = 'readme-text',
                                    description = 'Readme text content',
                                    value = '''The readme contents'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                @ExampleObject(
                                    name = 'readme-json',
                                    description = 'Readme JSON content',
                                    value = '''{"contents":"The readme contents"}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    def apiProjectFileGet() {
        if (!apiService.requireApi(request, response)) {
            return
        }
        def project = validateProjectConfigApiRequest()
        if (!project) {
            return
        }
        def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','text'],'text')
        if(!(params.filename in ['readme.md','motd.md'])){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['resource',params.filename],
                    format:respFormat
            ])
        }
        if(!project.existsFileResource(params.filename)){

            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['resource',params.filename],
                    format: respFormat
            ])
        }

        if(respFormat in ['text']){
            //write directly
            response.setContentType("text/plain")
            project.loadFileResource(params.filename,response.outputStream)
            flush(response)
        }else{

            def baos=new ByteArrayOutputStream()
            project.loadFileResource(params.filename,baos)
            renderProjectFile(baos.toString(),request,response, respFormat)
        }
    }

    @Delete('/project/{project}/{filename}')
    @Operation(
            method = "DELETE",
            summary = "Delete `readme.md` and `motd.md`",
            description = """Delete the `readme.md` and `motd.md` files, which are Markdown formatted and displayed in the Project listing page.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'filename',
                            in = ParameterIn.PATH,
                            description = '`readme.md` or `motd.md` file name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "204",
            description = "No content"
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    def apiProjectFileDelete() {
        if (!apiService.requireApi(request, response)) {
            return
        }
        def project = validateProjectConfigApiRequest()
        if (!project) {
            return
        }
        def respFormat = apiService.extractResponseFormat(request, response, ['xml','json','text'])
        if(!(params.filename in ['readme.md','motd.md'])){

            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['resource',params.filename],
                    format:respFormat
            ])
        }

        boolean done=project.deleteFileResource(params.filename)
        if(!done){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_CONFLICT,
                    message: "error",
                    format: respFormat
            ])
        }
        render(status: HttpServletResponse.SC_NO_CONTENT)
    }

    @Put('/project/{project}/config')
    @Operation(
            method = "PUT",
            summary = "Modify a project config",
            description = """Replaces all configuration data with the submitted values. Any existing configuration properties not included in the request will be removed.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            requestBody = @RequestBody(
                    content = [
                            @Content(
                                    mediaType = MediaType.APPLICATION_JSON,
                                    schema=@Schema(type='object'),
                                    examples = [
                                            @ExampleObject(
                                                    name = 'set-project-config',
                                                    summary = "Replace all project config settings",
                                                    value = '''{
    "key":"value",
    "key2":"value2..."
}'''
                                            )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.TEXT_PLAIN,
                                    schema=@Schema(type='string'),
                                    examples = [
                                            @ExampleObject(
                                                    name = 'set-project-config',
                                                    summary = "Replace all project config settings",
                                                    value = '''key=value
key2=value'''
                                            )
                                    ]
                            )
                    ]
            ),
            parameters = @Parameter(
                    name = 'project',
                    in = ParameterIn.PATH,
                    description = 'Project Name',
                    allowEmptyValue = false,
                    required = true,
                    schema = @Schema(implementation = String.class)
            )
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                    @ExampleObject('''{
    "key":"value",
    "key2":"value2..."
}'''
                                    )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='string'),
                            examples = [
                                    @ExampleObject('''key=value
key2=value'''
                                    )
                            ]
                    )
            ]
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_CONFIGURE)
    def apiProjectConfigPut() {
        if(!apiService.requireApi(request,response)){
            return
        }
        def project = authorizingProject.resource

        def allowedFormats = ['json', 'text']
        if (isAllowXml()) {
            allowedFormats << 'xml'
        }
        def respFormat = apiService.extractResponseFormat(request, response, allowedFormats, 'json')
        //parse config data
        def config=null
        def configProps=new Properties()
        def errors=[]
        if (request.format in ['text']) {
            def error=null
            try{
                configProps.load(request.inputStream)
            }catch (Throwable t){
                error=t.message
            }
            if(error){
                return apiService.renderErrorFormat(response, [
                        status: HttpServletResponse.SC_BAD_REQUEST,
                        message: error,
                        format: respFormat
                ])
            }
        }else{
            def succeed = apiService.parseJsonXmlWith(request, response, [
                    xml: { xml ->
                        config = [:]
                        xml?.property?.each {
                            config[it.'@key'.text()] = it.'@value'.text()
                        }
                    },
                    json: { json ->
                        config = json
                    }
            ])
            if(!succeed){
                return
            }
            configProps.putAll(config)

        }
        Properties currentProps = project.getProjectProperties() as Properties

        //validate plugin property values
        def projectScopedConfigs = frameworkService.discoverScopedConfiguration(configProps, "project.plugin")
        projectScopedConfigs.each { String svcName, Map<String, Map<String, String>> providers ->
            final pluginDescriptions = pluginService.listPluginDescriptions(svcName)
            providers.each { String provider, Map<String, String> providerConfig ->
                def desc = pluginDescriptions.find { it.name == provider }
                if (desc) {
                    def validation = frameworkService.validateDescription(desc, "", providerConfig)
                    if (!validation.valid) {
                        Validator.Report report = validation.report
                        errors << (
                                report.errors ?
                                        "${provider} configuration was invalid: " + report.errors :
                                        "${provider} configuration was invalid"
                        )
                    }
                }
            }
        }
        if(errors){
            return apiService.renderErrorFormat(response,[
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    message:errors,
                    format:respFormat
            ])
        }

        def result=frameworkService.setFrameworkProjectConfig(project.name,configProps)

        if(!result.success){
            return apiService.renderErrorFormat(response,[
                    status: HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    message:result.error,
                    format:respFormat
            ])
        }
        checkScheduleChanges(project, currentProps, configProps)
        respondProjectConfig(respFormat, project)
    }

    @Get('/project/{project}/config/{keypath}')
    @Operation(
            method = "GET",
            summary = "Get an individual project config by their key",
            description = """Retrieve an individual configuration properties by their key.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'keypath',
                            in = ParameterIn.PATH,
                            description = 'Key Path',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='object'),
                            examples = [
                                @ExampleObject(
                                    name = 'config-text',
                                    description = 'Project config in text format',
                                    value = '''key=value
key2=value'''
                                )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                @ExampleObject(
                                    name = 'config-json',
                                    description = 'Project config in JSON format',
                                    value = '''{
    "key":"value",
    "key2":"value2..."
}'''
                                )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "404",
            description = "Not found",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_CONFIGURE)
    def apiProjectConfigKeyGet() {
        if(!apiService.requireApi(request,response)){
            return
        }
        def project = authorizingProject.resource
        def key_ = apiService.restoreUriPath(request, params.keypath)

        def allowedFormats = ['json', 'text']
        if(isAllowXml()) {
            allowedFormats << 'xml'
        }
        def respFormat = apiService.extractResponseFormat(request, response, allowedFormats,'text')
        def properties = frameworkService.loadProjectProperties(project)
        if(null==properties.get(key_)){
            return apiService.renderErrorFormat(response,[
                    status:HttpServletResponse.SC_NOT_FOUND,
                    code: 'api.error.item.doesnotexist',
                    args:['property',key_],
                    format:respFormat
            ])
        }
        def value_ = properties.get(key_)
        switch (respFormat) {
            case 'text':
                render (contentType: 'text/plain', text: value_)
                break
            case 'xml':
                if(isAllowXml()) {
                    apiService.renderSuccessXml(request, response) {
                        property(key: key_, value: value_)
                    }
                    break
                }
            case 'json':
                // Converter form, not render(contentType:..){closure}: the closure form commits no
                // response on Grails 8, so the dispatcher falls through to view resolution and
                // answers 500 "Could not resolve view with name '<action>'".
                render([key: key_, value: value_] as JSON)
                break
        }
    }

    private void checkScheduleChanges(IRundeckProject project, Map propsBeforeChange, Map changedProps){
        def execDisabledChange = changedProps[ScheduledExecutionService.CONF_PROJECT_DISABLE_EXECUTION]
        def schedDisabledChange = changedProps[ScheduledExecutionService.CONF_PROJECT_DISABLE_SCHEDULE]

        if(execDisabledChange != null || schedDisabledChange != null){
            def disableEx = propsBeforeChange.get("project.disable.executions")
            def disableSched = propsBeforeChange.get("project.disable.schedule")

            boolean isExecutionDisabledNow  = disableEx && disableEx == 'true'
            boolean isScheduleDisabledNow = disableSched && disableSched == 'true'
            def newExecutionDisabledStatus =
                    execDisabledChange == 'true'
            def newScheduleDisabledStatus =
                    schedDisabledChange == 'true'

            boolean reschedule = ((isExecutionDisabledNow != newExecutionDisabledStatus)
                    || (isScheduleDisabledNow != newScheduleDisabledStatus))
            if(reschedule){
                frameworkService.handleProjectSchedulingEnabledChange(
                        project?.getName(),
                        isExecutionDisabledNow,
                        isScheduleDisabledNow,
                        newExecutionDisabledStatus,
                        newScheduleDisabledStatus
                )
            }
        }
    }

    @Put('/project/{project}/config/{keypath}')
    @Operation(
            method = "PUT",
            summary = "Set the value.",
            description = """Replace an individual configuration data with the submitted value.
The response, based on `Accept` header, can be returned in the Text, XML or Json format.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            requestBody = @RequestBody(
                    content = [
                            @Content(
                                    mediaType = MediaType.APPLICATION_JSON,
                                    schema=@Schema(type='object'),
                                    examples = [
                                            @ExampleObject(
                                                    name = 'set-project-config',
                                                    summary = "Replace an individual config settings",
                                                    value = '''{ "value" : "key value" }'''
                                            )
                                    ]
                            ),
                            @Content(
                                    mediaType = MediaType.TEXT_PLAIN,
                                    schema=@Schema(type='string'),
                                    examples = [
                                            @ExampleObject(
                                                    name = 'set-project-config',
                                                    summary = "Replace an individual config settings",
                                                    value = '''key value'''
                                            )
                                    ]
                            )
                    ]
            ),
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'keypath',
                            in = ParameterIn.PATH,
                            description = 'Key Path',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'enablePluginValidation',
                            in = ParameterIn.QUERY,
                            description = 'Enable plugin validation',
                            allowEmptyValue = false,
                            required = false,
                            schema = @Schema(implementation = Boolean.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Project details",
            content = [
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                    @ExampleObject('''{ "[KEY]" : "key value" }'''
                                    )
                            ]
                    ),
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema=@Schema(type='string'),
                            examples = [
                                    @ExampleObject('''key value'''
                                    )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request to put project config",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_CONFIGURE)
    def apiProjectConfigKeyPut() {
        if(!apiService.requireApi(request,response)){
            return
        }
        def project = authorizingProject.resource
        def key_ = apiService.restoreUriPath(request, params.keypath)
        boolean enablePluginValidation = params.get("enablePluginValidation", false)

        if(featureService.featurePresent(Features.API_PROJECT_CONFIG_VALIDATION)){
            enablePluginValidation = true
        }

        def allowedFormats = ['json', 'text']
        if(isAllowXml()) {
            allowedFormats << 'xml'
        }
        def respFormat = apiService.extractResponseFormat(request, response, allowedFormats)
        def value_=null
        def errors=[]
        if(request.format in ['text']){
           value_ = request.inputStream.text
        }else{
            def succeeded = apiService.parseJsonXmlWith(request,response,[
                    xml:{xml->
                        value_ = xml?.'@value'?.text()
                    },
                    json:{json->
                        value_ = json?.value
                    }
            ])
            if(!succeeded){
                return
            }
        }
        if(!value_){
            return apiService.renderErrorFormat(response,[
                    status:HttpServletResponse.SC_BAD_REQUEST,
                    code:'api.error.invalid.request',
                    args:["value was not specified"],
                    format:respFormat
            ])
        }
        def propValueBefore = project.getProperty(key_)
        if(propValueBefore){
            propValueBefore = new Properties([(key_): propValueBefore])
        }else{
            propValueBefore = new Properties([(key_): ''])
        }

        Map prop = [(key_): value_]
        Map currentProps = frameworkService.getFrameworkProject(project.name).getProjectProperties()
        Properties mergedProjProps = new Properties(currentProps + prop)

        Properties projProp = new Properties(prop)

        if(enablePluginValidation){
            //validate plugin property values
            def projectScopedConfigs = frameworkService.discoverScopedConfiguration(mergedProjProps, "project.plugin")
            projectScopedConfigs.each { String svcName, Map<String, Map<String, String>> providers ->
                final pluginDescriptions = pluginService.listPluginDescriptions(svcName)
                providers.each { String provider, Map<String, String> providerConfig ->
                    def desc = pluginDescriptions.find { it.name == provider }
                    if (desc) {
                        def validation = frameworkService.validateDescription(desc, "", providerConfig)
                        if (!validation.valid) {
                            Validator.Report report = validation.report
                            errors << (
                                    report.errors ?
                                            "${provider} configuration was invalid: " + report.errors :
                                            "${provider} configuration was invalid"
                            )
                        }
                    }
                }
            }
            if(errors){
                return apiService.renderErrorFormat(response,[
                        status: HttpServletResponse.SC_BAD_REQUEST,
                        message:errors,
                        format:respFormat
                ])
            }
        }

        def result=frameworkService.updateFrameworkProjectConfig(project.name, projProp,null)

        if(!result.success){
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    message:result.error,
                    format: respFormat
            ])
        }
        def resultValue= project.getProperty(key_)
        propValueBefore
        checkScheduleChanges(project, propValueBefore, new Properties([(key_): resultValue]))

        switch (respFormat) {
            case 'text':
                render(contentType: 'text/plain', text: resultValue)
                break
            case 'xml':

                if(isAllowXml()) {
                    apiService.renderSuccessXml(request, response) {
                        property(key: key_, value: resultValue)
                    }
                    break
                }
            case 'json':
                // Converter form, not render(contentType:..){closure}: the closure form commits no
                // response on Grails 8, so the dispatcher falls through to view resolution and
                // answers 500 "Could not resolve view with name '<action>'".
                render([key: key_, value: value_] as JSON)
                break
        }
    }

    @Delete('/project/{project}/config/{keypath}')
    @Operation(
            method = "DELETE",
            summary = "Delete the key",
            description = """Delete an individual configuration properties by their key.

Authorization required: `configure` access for `project` resource type or `admin` or `app_admin` access for `user` resource type.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'keypath',
                            in = ParameterIn.PATH,
                            description = 'Key Path',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "204",
            description = "No content"
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_CONFIGURE)
    def apiProjectConfigKeyDelete() {
        if (!apiService.requireApi(request, response)) {
            return null
        }
        def project = authorizingProject.resource
        def key = apiService.restoreUriPath(request, params.keypath)
        def respFormat = apiService.extractResponseFormat(request, response, ['xml', 'json','text'],'json')

        def result=frameworkService.removeFrameworkProjectConfigProperties(project.name,[key] as Set)
        if (!result.success) {
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    message: result.error,
                    format: respFormat
            ])
        }
        render(status: HttpServletResponse.SC_NO_CONTENT)
    }

    @Get('/project/{project}/export')
    @Operation(
            method = "GET",
            summary = "Export a zip archive of the project.",
            description = """Performs the export to a zip archive of the project synchronously.  _For large projects, consider using the async export endpoint instead._
Optional parameters:

* executionIds a list (comma-separated) of execution IDs. If this is specified then the archive will contain only executions that are specified, and will not contain Jobs, ACLs, or project configuration/readme files.
* optionally use POST method with with application/x-www-form-urlencoded content for large lists of execution IDs
* optionally, specify executionIds multiple times, with a single ID per entry.

In APIv19 or later:

By default, exportALL=true. So, in order to not export empty data, you need to include one of the parameter flags.

In APIv28 or later:

* exportScm true/false, include project SCM configuration, if authorized

In APIv34 or later:

* exportWebhooks true/false, include project webhooks in the archive
* whkIncludeAuthTokens true/false, include the auth token information when exporting webhooks, if not included the auth tokens will be regenerated upon import

Requires `export` authorization for the project resource.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(name = 'executionIds', required = false, in = ParameterIn.QUERY, description = 'List of execution to include to the exported archive', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportAll', required = false, in = ParameterIn.QUERY, description = 'true/false, include all project contents (default: true)', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportJobs', required = false, in = ParameterIn.QUERY, description = 'true/false, include jobs', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportExecutions', required = false, in = ParameterIn.QUERY, description = 'true/false, include executions', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportConfigs', required = false, in = ParameterIn.QUERY, description = 'true/false, include project configuration', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportReadmes', required = false, in = ParameterIn.QUERY, description = 'true/false, include project readme/motd files', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportAcls', required = false, in = ParameterIn.QUERY, description = 'true/false, include project ACL Policy files, if authorized', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.calendars', required = false, in = ParameterIn.QUERY, description = 'true/false, include project calendars', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.Schedule%20Definitions', required = false, in = ParameterIn.QUERY, description = 'true/false, include schedule definitions', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.tours-manager', required = false, in = ParameterIn.QUERY, description = 'true/false, include tours manager', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.node-wizard', required = false, in = ParameterIn.QUERY, description = 'true/false, include node wizard', schema = @Schema(implementation = String.class)),
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "The project exported zip archive file",
            content = @Content(mediaType = "application/zip", schema = @Schema(implementation = OutputStream))
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request if it has error in the parameters",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_EXPORT)
    def apiProjectExport(ProjectArchiveParams archiveParams) {
        if(!apiService.requireApi(request,response)){
            return
        }
        bindProjectFromParams(archiveParams)
        def project = authorizingProject.resource
        def respFormat = apiService.extractResponseFormat(request, response, ['xml', 'json'], 'xml')
        if (archiveParams.hasErrors()) {
            return apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    code  : 'api.error.invalid.request',
                    args  : [archiveParams.errors.allErrors.collect { g.message(error: it) }.join("; ")],
                    format: respFormat
            ]
            )
        }
        if (params.async) {
            if (!apiService.requireApi(request, response, ApiVersions.V19)) {
                return
            }
        }
        def framework = frameworkService.rundeckFramework

        AuthContext authContext = systemAuthContext
        if (request.api_version < ApiVersions.V28) {
            archiveParams.exportScm = false
        }
        archiveParams.cleanComponentOpts()

        //nb: compatibility with API v34
        if (request.api_version>= ApiVersions.V34 && (params.exportWebhooks == 'true'||params.exportAll == 'true')) {
            if (archiveParams.exportComponents != null) {
                archiveParams.exportComponents[WebhooksProjectComponent.COMPONENT_NAME] = true
            } else {
                archiveParams.exportComponents = [(WebhooksProjectComponent.COMPONENT_NAME): true]
            }
            if (archiveParams.exportOpts == null) {
                archiveParams.exportOpts = [:]
            }
            if (archiveParams.exportOpts[WebhooksProjectComponent.COMPONENT_NAME] == null) {
                archiveParams.exportOpts.put(WebhooksProjectComponent.COMPONENT_NAME, [:])
            }
            archiveParams.exportOpts[WebhooksProjectComponent.COMPONENT_NAME][
                WebhooksProjectExporter.INLUDE_AUTH_TOKENS] = params.whkIncludeAuthTokens
            archiveParams.exportOpts[WebhooksProjectComponent.COMPONENT_NAME][
                    WebhooksProjectExporter.WHK_REGEN_UUID] = params.whkRegenUuid
        }

        ProjectArchiveExportRequest options
        if (params.executionIds) {
            def archopts=new ArchiveOptions(all: false, executionsOnly: true)
            archopts.parseExecutionsIds(params.executionIds)
            options = archopts
        } else if (request.api_version >= ApiVersions.V19) {
            options = archiveParams.toArchiveOptions()
        } else {
            options = new ArchiveOptions(all: true)
        }
        if (params.async && params.async.asBoolean()) {

            def token = projectService.exportProjectToFileAsync(
                    project,
                    framework,
                    session.user,
                    options,
                    authContext
            )

            File outfile = projectService.promiseReady(session.user, token)
            def percentage = projectService.promiseSummary(session.user, token).percent()
            return respond(
                    new ProjectExport(token: token, ready: null != outfile, percentage: percentage),
                    [formats: responseFormats]
            )
        }
        SimpleDateFormat dateFormater = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        def dateStamp = dateFormater.format(new Date());
        response.setContentType("application/zip")
        response.setHeader("Content-Disposition", "attachment; filename=\"${project.name}-${dateStamp}.rdproject.jar\"")
        projectService.exportProjectToOutputStream(
                project,
                framework,
                response.outputStream,
                null,
                options,
                authContext
        )
    }

    @Get('/project/{project}/export/async')
    @Operation(
            method = "GET",
            summary = "Export a zip archive of the project asynchronously.",
            description = """Performs the export to a zip archive of the project asynchronously.
Use the Token result to query the export status and to retrieve the result once ready 
Optional parameters:

* executionIds a list (comma-separated) of execution IDs. If this is specified then the archive will contain only executions that are specified, and will not contain Jobs, ACLs, or project configuration/readme files.
* optionally use POST method with with application/x-www-form-urlencoded content for large lists of execution IDs
* optionally, specify executionIds multiple times, with a single ID per entry.

In APIv19 or later:

By default, exportALL=true. So, in order to not export empty data, you need to include one of the parameter flags.

In APIv28 or later:

* exportScm true/false, include project SCM configuration, if authorized

In APIv34 or later:

* exportWebhooks true/false, include project webhooks in the archive
* whkIncludeAuthTokens true/false, include the auth token information when exporting webhooks, if not included the auth tokens will be regenerated upon import

Requires `export` authorization for the project resource.""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(name = 'executionIds', required = false, in = ParameterIn.QUERY, description = 'List of execution to include to the exported archive', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportAll', required = false, in = ParameterIn.QUERY, description = 'true/false, include all project contents (default: true)', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportJobs', required = false, in = ParameterIn.QUERY, description = 'true/false, include jobs', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportExecutions', required = false, in = ParameterIn.QUERY, description = 'true/false, include executions', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportConfigs', required = false, in = ParameterIn.QUERY, description = 'true/false, include project configuration', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportReadmes', required = false, in = ParameterIn.QUERY, description = 'true/false, include project readme/motd files', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportAcls', required = false, in = ParameterIn.QUERY, description = 'true/false, include project ACL Policy files, if authorized', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.calendars', required = false, in = ParameterIn.QUERY, description = 'true/false, include project calendars', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.Schedule%20Definitions', required = false, in = ParameterIn.QUERY, description = 'true/false, include schedule definitions', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.tours-manager', required = false, in = ParameterIn.QUERY, description = 'true/false, include tours manager', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'exportComponents.node-wizard', required = false, in = ParameterIn.QUERY, description = 'true/false, include node wizard', schema = @Schema(implementation = String.class)),
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Returns the Token to retrieve export status and download zip achive",
            content = [
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                    @ExampleObject('''{
    "token":"[TOKEN]",
    "ready":true/false,
    "percentage":int,
}'''
                                    )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request if it has error in the parameters",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    protected def apiProjectExportAsync_docs() {}

    @Post('/project/{project}/export')
    @Operation(
        method = 'POST',
        summary = 'Export a zip archive of the project (POST).',
        description = '''Performs the export to a zip archive of the project synchronously using POST method. _For large projects, consider using the async export endpoint instead._

This is useful for large lists of execution IDs that exceed URL length limits when using GET.

Parameters can be sent as application/x-www-form-urlencoded or as query parameters.

Optional parameters:

* executionIds a list (comma-separated) of execution IDs, or specified multiple times with a single ID per entry. If this is specified then the archive will contain only executions that are specified, and will not contain Jobs, ACLs, or project configuration/readme files.

In APIv19 or later:

By default, exportALL=true. So, in order to not export empty data, you need to include one of the parameter flags.

In APIv28 or later:

* exportScm true/false, include project SCM configuration, if authorized

In APIv34 or later:

* exportWebhooks true/false, include project webhooks in the archive
* whkIncludeAuthTokens true/false, include the auth token information when exporting webhooks, if not included the auth tokens will be regenerated upon import

Requires `export` authorization for the project resource.''',
        tags = ['Project'],
        operationId = 'apiProjectExportPost_docs',
        parameters = [
            @Parameter(
                name = 'project',
                in = ParameterIn.PATH,
                description = 'Project Name',
                required = true,
                schema = @Schema(type = 'string')
            ),
            @Parameter(
                name = 'executionIds',
                in = ParameterIn.QUERY,
                description = 'A list (comma-separated) of execution IDs',
                required = false,
                schema = @Schema(type = 'string')
            ),
            @Parameter(
                name = 'exportAll',
                in = ParameterIn.QUERY,
                description = 'Export all project contents (default: true)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportJobs',
                in = ParameterIn.QUERY,
                description = 'Include job definitions',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportExecutions',
                in = ParameterIn.QUERY,
                description = 'Include execution history',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportConfigs',
                in = ParameterIn.QUERY,
                description = 'Include project configuration',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportReadmes',
                in = ParameterIn.QUERY,
                description = 'Include readme/motd files',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportAcls',
                in = ParameterIn.QUERY,
                description = 'true/false, include project ACL Policy files, if authorized',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportScm',
                in = ParameterIn.QUERY,
                description = 'Include SCM configuration (API v28+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportWebhooks',
                in = ParameterIn.QUERY,
                description = 'Include webhooks (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'whkIncludeAuthTokens',
                in = ParameterIn.QUERY,
                description = 'Include auth tokens when exporting webhooks (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'whkRegenUuid',
                in = ParameterIn.QUERY,
                description = 'Regenerate UUIDs for webhooks on import (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            )
        ]
    )
    @ApiResponse(
        responseCode = '200',
        description = 'The project exported zip archive file',
        content = @Content(
            mediaType = 'application/zip',
            schema = @Schema(type = 'string', format = 'binary')
        )
    )
    @ApiResponse(
        responseCode = '400',
        description = 'Bad request if it has error in the parameters',
        content = @Content(
            mediaType = MediaType.APPLICATION_JSON,
            schema = @Schema(implementation = ApiErrorResponse)
        )
    )
    protected def apiProjectExportPost_docs() {}

    @Post('/project/{project}/export/async')
    @Operation(
        method = 'POST',
        summary = 'Export a zip archive of the project asynchronously (POST).',
        description = '''Performs the export to a zip archive of the project asynchronously using POST method.
This is useful for large lists of execution IDs that exceed URL length limits.

Parameters can be sent as application/x-www-form-urlencoded or as query parameters.

Optional parameters:

* executionIds a list (comma-separated) of execution IDs, or specified multiple times with a single ID per entry. If this is specified then the archive will contain only executions that are specified, and will not contain Jobs, ACLs, or project configuration/readme files.

In APIv19 or later:

By default, exportALL=true. So, in order to not export empty data, you need to include one of the parameter flags.

In APIv28 or later:

* exportScm true/false, include project SCM configuration, if authorized

In APIv34 or later:

* exportWebhooks true/false, include project webhooks in the archive
* whkIncludeAuthTokens true/false, include the auth token information when exporting webhooks, if not included the auth tokens will be regenerated upon import

Requires `export` authorization for the project resource.

Since: v19''',
        tags = ['Project'],
        operationId = 'apiProjectExportAsyncPost_docs',
        parameters = [
            @Parameter(
                name = 'project',
                in = ParameterIn.PATH,
                description = 'Project Name',
                required = true,
                schema = @Schema(type = 'string')
            ),
            @Parameter(
                name = 'executionIds',
                in = ParameterIn.QUERY,
                description = 'A list (comma-separated) of execution IDs',
                required = false,
                schema = @Schema(type = 'string')
            ),
            @Parameter(
                name = 'exportAll',
                in = ParameterIn.QUERY,
                description = 'Export all project contents (default: true)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportJobs',
                in = ParameterIn.QUERY,
                description = 'Include job definitions',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportExecutions',
                in = ParameterIn.QUERY,
                description = 'Include execution history',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportConfigs',
                in = ParameterIn.QUERY,
                description = 'Include project configuration',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportReadmes',
                in = ParameterIn.QUERY,
                description = 'Include readme/motd files',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportAcls',
                in = ParameterIn.QUERY,
                description = 'true/false, include project ACL Policy files, if authorized',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportScm',
                in = ParameterIn.QUERY,
                description = 'Include SCM configuration (API v28+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'exportWebhooks',
                in = ParameterIn.QUERY,
                description = 'Include webhooks (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'whkIncludeAuthTokens',
                in = ParameterIn.QUERY,
                description = 'Include auth tokens when exporting webhooks (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            ),
            @Parameter(
                name = 'whkRegenUuid',
                in = ParameterIn.QUERY,
                description = 'Regenerate UUIDs for webhooks on import (API v34+)',
                required = false,
                schema = @Schema(type = 'boolean')
            )
        ]
    )
    @ApiResponse(
        responseCode = '200',
        description = 'Returns the Token to retrieve export status and download zip archive',
        content = @Content(
            mediaType = MediaType.APPLICATION_JSON,
            schema = @Schema(implementation = ProjectExport)
        )
    )
    @ApiResponse(
        responseCode = '400',
        description = 'Bad request if it has error in the parameters',
        content = @Content(
            mediaType = MediaType.APPLICATION_JSON,
            schema = @Schema(implementation = ApiErrorResponse)
        )
    )
    protected def apiProjectExportAsyncPost_docs() {}


    @Get('/project/{project}/export/status/{token}')
    @Operation(
            method = "GET",
            summary = "Get the status of an async export request",
            description = """Get the status of an async export request. 
Retrieve the result once ready with `/api/V/project/[PROJECT]/export/download/[TOKEN]`.

Requires `export` authorization for the project resource.
Since: v19""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'token',
                            in = ParameterIn.PATH,
                            description = 'Token to retrieve export status',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "Returns the Token to retrieve export status and download zip achive",
            content = [
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                    @ExampleObject('''{
    "token":"[TOKEN]",
    "ready":true/false,
    "percentage":int,
}'''
                                    )
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request if it has error in the parameters",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    def apiProjectExportAsyncStatus() {
        def token = params.token
        if (!apiService.requireApi(request, response, ApiVersions.V19)) {
            return
        }
        if (!apiService.requireParameters(params, response, ['token'])) {
            return
        }
        if (!apiService.requireExists(
                response,
                projectService.hasPromise(session.user, token),
                ['Export Request Token', token]
        )) {
            return
        }

        if (projectService.promiseError(session.user, token)) {
            apiService.renderErrorFormat(response, [
                    status: HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    code  : 'api.error.project.archive.failure',
                    args  : [token, projectService.promiseError(session.user, token).message]
            ]
            )
        }
        File outfile = projectService.promiseReady(session.user, token)
        def percentage = projectService.promiseSummary(session.user, token).percent()
        respond(
                new ProjectExport(token: token, ready: null != outfile, percentage: percentage),
                [formats: responseFormats]
        )
    }

    @Get('/project/{project}/export/download/{token}')
    @Operation(
            method = "GET",
            summary = "Download the zip archive file",
            description = """Download the archive file once the export status is `ready`.

Requires `export` authorization for the project resource.
Since: v19""",
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(
                            name = 'token',
                            in = ParameterIn.PATH,
                            description = 'Token to retrieve export status',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    )
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = "The project exported zip archive file",
            content = @Content(mediaType = "application/zip", schema = @Schema(implementation = OutputStream))
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    def apiProjectExportAsyncDownload() {
        def token = params.token
        if (!apiService.requireApi(request, response, ApiVersions.V19)) {
            return
        }
        if (!apiService.requireParameters(params, response, ['token'])) {
            return
        }
        if (!apiService.requireExists(
                response,
                projectService.hasPromise(session.user, token),
                ['Export Request Token', token]
        )) {
            return
        }

        File outfile = projectService.promiseReady(session.user, token)
        if (!apiService.requireExists(
                response,
                outfile,
                ['Export File for Token', token]
        )) {
            return
        }

        SimpleDateFormat dateFormater = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        Date date = projectService.promiseRequestStarted(session.user, token)
        def dateStamp = dateFormater.format(null != date ? date : new Date());
        //output the file as an attachment
        response.setContentType("application/zip")
        response.setHeader(
                "Content-Disposition",
                "attachment; filename=\"${params.project}-${dateStamp}.rdproject.jar\""
        )

        try {
            outfile.withInputStream { instream ->
                Streams.copy(instream, response.outputStream, false)
            }
        } catch (Exception e) {
            log.error("Failed to deliver project export file for ${params.project}", e)
            throw new ProjectServiceException("Failed to deliver export file: ${ClientErrorMessages.publicMessage(e)}", e)
        } finally {
            projectService.releasePromise(session.user, token)
        }
    }

    @Put('/project/{project}/import')
    @Operation(
            method = "PUT",
            summary = "Import a zip archive.",
            description = """Import a zip archive to the project.
Note: the import status indicates "failed" if any Jobs had failures, otherwise it indicates "successful" even if other files in the archive were not imported.

Requires `import` authorization for the project resource.""",
            requestBody = @RequestBody(content = @Content(mediaType = "application/zip", schema = @Schema(implementation = InputStream))),
            parameters = [
                    @Parameter(
                            name = 'project',
                            in = ParameterIn.PATH,
                            description = 'Project Name',
                            allowEmptyValue = false,
                            required = true,
                            schema = @Schema(implementation = String.class)
                    ),
                    @Parameter(name = 'jobUuidOption', required = false, in = ParameterIn.QUERY,
                            description = '''Option declaring how duplicate Job UUIDs should be handled. 
If preserve (default) then imported job UUIDs will not be modified, and may conflict with jobs in other projects. 
If remove then all job UUIDs will be removed before importing.''', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'importExecutions', required = false, in = ParameterIn.QUERY, description = '''If true, import all executions and logs from the archive (default). 
If false, do not import executions or logs.''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importConfig', required = false, in = ParameterIn.QUERY, description = '''If true, import the project configuration from the archive. 
If false, do not import the project configuration (default).''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importACL', required = false, in = ParameterIn.QUERY, description = '''If true, import all of the ACL Policies from the archive. 
If false, do not import the ACL Policies (default).''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importScm', required = false, in = ParameterIn.QUERY, description = '''If true, import SCM configuration from the archive. 
If false, do not import the SCM configuration (default).''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importWebhooks', required = false, in = ParameterIn.QUERY, description = '''In APIv34 or later: If true, import the webhooks in the archive. 
If false, do not import webhooks (default).''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'whkRegenAuthTokens', required = false, in = ParameterIn.QUERY, description = '''In APIv34 or later: If true, always regenerate the auth tokens associated with the webhook. 
If false, the webhook auth token in the archive will be imported. 
If no auth token info was included with the webhook, it will be generated (default).''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importNodesSources', required = false, in = ParameterIn.QUERY, description = '''In APIv38 or later: If true, import Node Resources Source defined on project properties. 
If false, do not import the nodes sources.''', schema = @Schema(implementation = Boolean.class)),
                    @Parameter(name = 'importComponents.NAME', required = false, in = ParameterIn.QUERY, description = '''Enable a component for import.
Project archives may contain "components" which can be imported, beyond the base set of contents. This includes some data used by Runbook Automation (prev. Rundeck Enterprise) features.

For example, to enable Webhook import, you could use `importWebhooks` and `whkRegenAuthTokens` params, but those are simply shortcuts for the following parameters:

* `importComponents.webhooks=true&importOpts.webhooks.regenAuthTokens=true`

Import schedules definitions:

* `importComponents.Schedule%20Definitions=true`''', schema = @Schema(implementation = String.class)),
                    @Parameter(name = 'importOpts.NAME.KEY', required = false, in = ParameterIn.QUERY, description = 'Set a component option. See `importComponents.NAME` parameter description', schema = @Schema(implementation = String.class))
            ]
    )
    @Tags(
            [
                    @Tag(name="Project")
            ]
    )
    @ApiResponse(
            responseCode = "200",
            description = """Note: the import status indicates "failed" if any Jobs had failures, otherwise it indicates "successful" even if other files in the archive were not imported.

Response will indicate whether the imported contents had any errors.

Note: `other_errors` included since API v35""",
            content = [
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema=@Schema(type='object'),
                            examples = [
                                    @ExampleObject(name = 'successful-result', description = 'All imported jobs and files were successful' , value = '''{"import_status":"successful"}'''),
                                    @ExampleObject(name = 'status-failed-result', description = 'Some imported files failed' , value = '''{
    "import_status":"failed",
    "errors": [
        "Job ABC could not be validated: ...",
        "Job XYZ could not be validated: ..."
    ],
    "execution_errors": [
        "Execution 123 could not be imported: ...",
        "Execution 456 could not be imported: ..."
    ],
    "acl_errors": [
        "file.aclpolicy could not be validated: ...",
        "file2.aclpolicy could not be validated: ..."
    ],
    "other_errors": [
        "webhooks could not be validated: ..."
    ]
}''')
                            ]
                    )
            ]
    )
    @ApiResponse(
            responseCode = "400",
            description = "Bad request if it has error in the parameters",
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON,
                    schema = @Schema(implementation = ApiErrorResponse)
            )
    )
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_IMPORT)
    def apiProjectImport(ProjectArchiveParams archiveParams){
        if(!apiService.requireApi(request,response)){
            return
        }
        bindProjectFromParams(archiveParams)
        def project = authorizingProject.resource
        if(!apiService.requireRequestFormat(request,response,['application/zip'])){
            return
        }

        def respFormat='json'
        if(isAllowXml()) {
            respFormat = apiService.extractResponseFormat(request, response, ['xml', 'json'], 'json')
        }

        if(archiveParams.hasErrors()){
            return apiService.renderErrorFormat(response,[
                    status:HttpServletResponse.SC_BAD_REQUEST,
                    code: 'api.error.invalid.request',
                    args: [archiveParams.errors.allErrors.collect{g.message(error: it)}.join("; ")],
                    format:respFormat
            ])
        }

        def framework = frameworkService.rundeckFramework

        AuthContext appContext = systemAuthContext
        //uploaded file

        //verify acl access requirement
        //TODO project acl authorized access
        if (archiveParams.importACL &&
                !rundeckAuthContextProcessor.authorizeApplicationResourceAny(
                        appContext,
                        rundeckAuthContextProcessor.authResourceForProjectAcl(project.name),
                        [AuthConstants.ACTION_CREATE, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
                )
        ) {

            apiService.renderErrorFormat(response,
                                         [
                                                 status: HttpServletResponse.SC_FORBIDDEN,
                                                 code  : "api.error.item.unauthorized",
                                                 args  : [AuthConstants.ACTION_CREATE, "ACL for Project", project.name]
                                         ]
            )
            return null
        }
        if (archiveParams.importScm && request.api_version >= ApiVersions.V28) {
            //verify scm access requirement
            if (archiveParams.importScm ) {
                authorizingProject.authorize(RundeckAccess.Project.APP_CONFIGURE)
            }
        }else{
            archiveParams.importScm=false
        }

        def stream = request.getInputStream()
        def len = request.getContentLength()
        if(0==len){
            return apiService.renderErrorFormat(response,[
                    status: HttpServletResponse.SC_BAD_REQUEST,
                    code: 'api.error.invalid.request',
                    args: ['No content'],
                    format:respFormat
            ])
        }
        archiveParams.cleanComponentOpts()

        //nb: compatibility with API v34
        if (request.api_version>= ApiVersions.V34 && params.importWebhooks == 'true') {
            if (archiveParams.importComponents != null) {
                archiveParams.importComponents[WebhooksProjectComponent.COMPONENT_NAME] = true
            } else {
                archiveParams.importComponents = [(WebhooksProjectComponent.COMPONENT_NAME): true]
            }
            if (archiveParams.importOpts == null) {
                archiveParams.importOpts = [:]
            }
            if (archiveParams.importOpts[WebhooksProjectComponent.COMPONENT_NAME] == null) {
                archiveParams.importOpts.put(WebhooksProjectComponent.COMPONENT_NAME, [:])
            }
            archiveParams.importOpts[WebhooksProjectComponent.COMPONENT_NAME][
                WebhooksProjectImporter.WHK_REGEN_AUTH_TOKENS] = params.whkRegenAuthTokens
            archiveParams.importOpts[WebhooksProjectComponent.COMPONENT_NAME][
                    WebhooksProjectImporter.WHK_REGEN_UUID] = params.whkRegenUuid
        }

        //previous version must import nodes together with the project config
        if(request.api_version <= ApiVersions.V38) {
            archiveParams.importNodesSources = archiveParams.importConfig
        }
        if (archiveParams.importConfig || archiveParams.importNodesSources) {
            authorizingProject.authorize(RundeckAccess.Project.APP_CONFIGURE)
        }

        if( asyncImportService.statusFileExists(project.name) ){
            if( projectService.isIncompleteAsyncImportForProject(project.name) ){
                return apiService.renderErrorFormat(response,[
                        status: HttpServletResponse.SC_BAD_REQUEST,
                        code: 'api.error.async.import.status.file.exist',
                        args: [project.name],
                        format:respFormat
                ])
            }
            projectService.restartAsyncImport(project.name)
        }

        def result = projectService.handleApiImport(
                framework,
                projectAuthContext,
                project,
                stream,
                archiveParams
        )

        switch (respFormat) {

            case 'xml':
                if(isAllowXml()) {
                    apiService.renderSuccessXml(request, response) {
                        delegate.'import'(status: result.success ? 'successful' : 'failed', successful: result.success) {
                            if (!result.success) {
                                //list errors
                                delegate.'errors'(count: result.joberrors.size()) {
                                    result.joberrors.each {
                                        delegate.'error'(it)
                                    }
                                }
                            }
                            if (result.execerrors) {
                                delegate.'executionErrors'(count: result.execerrors.size()) {
                                    result.execerrors.each {
                                        delegate.'error'(it)
                                    }
                                }
                            }
                            if (result.aclerrors) {
                                delegate.'aclErrors'(count: result.aclerrors.size()) {
                                    result.aclerrors.each {
                                        delegate.'error'(it)
                                    }
                                }
                            }
                            if (result.scmerrors) {
                                delegate.'scmErrors'(count: result.scmerrors.size()) {
                                    result.scmerrors.each {
                                        delegate.'error'(it)
                                    }
                                }
                            }
                            if (request.api_version > ApiVersions.V34) {
                                if (result.importerErrors) {
                                    delegate.'otherErrors'(count: result.importerErrors.size()) {
                                        result.importerErrors.each {
                                            delegate.'error'(it)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    break;
                }
            case 'json':
                // The closure form of render(contentType:'application/json'){..} leaves this
                // action with no committed response on Grails 8: the dispatcher then falls through
                // to view resolution and answers 500 "Could not resolve view with name
                // 'apiProjectImport'" on an import that had already completed successfully.
                // apiProjectConfigKeyGet/Put in this file hit the same failure and were
                // converted the same way.
                Map importResult = [
                        import_status: result.success ? 'successful' : 'failed',
                        successful   : result.success
                ]
                if (!result.success) {
                    //list errors
                    importResult.errors = result.joberrors
                }
                if (result.execerrors) {
                    importResult.execution_errors = result.execerrors
                }
                if (result.aclerrors) {
                    importResult.acl_errors = result.aclerrors
                }
                if (result.scmerrors) {
                    importResult.scm_errors = result.scmerrors
                }
                if (request.api_version > ApiVersions.V34 && result.importerErrors) {
                    importResult.other_errors = result.importerErrors
                }
                render(importResult as JSON)
                break;
        }
    }

    /**
     * Status endpoint, gives status for the given project if the process has been started (status file exists in db)
     *
     * @param project (name) - mandatory to hit the endpoint
     * @return JSON with info
     */
    @RdAuthorizeProject(RundeckAccess.Project.AUTH_APP_IMPORT)
    def apiProjectAsyncImportStatus(){
        def statusFileContent
        def projectName = params.project as String
        try{
            if( !projectName ){
                return apiService.renderErrorFormat(response,[
                        status: HttpServletResponse.SC_BAD_REQUEST,
                        code: 'api.error.async.import.projectName.param.missing',
                ])
            }
            statusFileContent = projectService.getAsyncImportStatusFileForProject(projectName)
        }catch(Exception e){
            log.error("Failed to read async import status for project ${projectName}", e)
            return apiService.renderErrorFormat(response,[
                    status: HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    code: 'api.error.async.import.status.file.retrieval.error',
                    args: [ClientErrorMessages.publicMessage(e)]
            ])
        }
        render(
                contentType: 'application/json', text:
                (
                        [
                                lastUpdate        : statusFileContent.lastUpdate,
                                lastUpdated       : statusFileContent.lastUpdated,
                                errors            : statusFileContent.errors ? statusFileContent.errors : "No errors."
                        ]
                ) as JSON
        )
    }

    @Get('/project/{project}/meta')
    @Operation(
        method = "GET",
        summary = "Get Project UI Metadata",
        description = """Get project metadata.

Requires `read` authorization for the project resource.
Since: v46"""

    )
    @Tags(
        [
            @Tag(name="Project")
        ]
    )
    @ApiResponse(
        responseCode = '200',
        description = "Project Metadata results",
        content = [
            @Content(
                mediaType = MediaType.APPLICATION_JSON,
                array = @ArraySchema(schema = @Schema(implementation = ItemMeta))
            )
        ]

    )
    @GrailsCompileStatic
    @RdAuthorizeProject(RundeckAccess.General.AUTH_APP_READ)
    def apiProjectMeta(
        @Parameter(
            name = 'project',
            in = ParameterIn.PATH,
            description = 'Project name',
            required = true,
            schema = @Schema(type = 'string')
        ) String project,
        @Parameter(
            name = 'meta',
            in = ParameterIn.QUERY,
            description = 'Comma-separated list of metadata items to include, or "*" for all (default)',
            schema = @Schema(type = 'string')
        ) String meta
    ) {
        if (!apiService.requireApi(request, response, ApiVersions.V46)) {
            return
        }
        if (!meta) {
            meta = '*'
        }
        def result = projectService.loadProjectMetaItems(
            project,
            new HashSet<>(meta.split(',').toList()),
            projectAuthContext
        )

        respond result
    }
}
