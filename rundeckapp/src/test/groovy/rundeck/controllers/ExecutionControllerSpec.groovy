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

import asset.pipeline.grails.AssetMethodTagLib
import asset.pipeline.grails.AssetProcessorService
import com.dtolabs.rundeck.core.logging.internal.DefaultLogEvent
import com.dtolabs.rundeck.app.internal.logging.FSStreamingLogReader
import com.dtolabs.rundeck.core.logging.internal.RundeckLogFormat
import com.dtolabs.rundeck.app.support.ExecutionQuery
import com.dtolabs.rundeck.core.common.Framework
import com.dtolabs.rundeck.core.common.IRundeckProjectConfig
import com.dtolabs.rundeck.core.common.ProjectManager
import com.dtolabs.rundeck.core.config.FeatureService
import com.dtolabs.rundeck.core.execution.ExecutionTypes
import com.dtolabs.rundeck.core.execution.logstorage.ExecutionFileState
import com.dtolabs.rundeck.core.logging.LogEvent
import com.dtolabs.rundeck.core.logging.LogLevel
import com.dtolabs.rundeck.core.logging.LogUtil
import com.dtolabs.rundeck.core.logging.StreamingLogReader
import grails.testing.gorm.DataTest
import grails.testing.web.controllers.ControllerUnitTest
import org.grails.plugins.codecs.JSONCodec
import org.rundeck.app.AppConstants
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.app.web.WebExceptionHandler
import org.rundeck.core.auth.access.NotFound
import org.rundeck.app.authorization.domain.execution.AuthorizingExecution
import org.rundeck.app.authorization.domain.AppAuthorizer
import org.rundeck.core.auth.AuthConstants
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.core.auth.web.RdAuthorizeAdhoc
import org.rundeck.core.auth.web.RdAuthorizeExecution
import org.rundeck.core.auth.web.RdAuthorizeProject
import org.rundeck.core.auth.web.RdAuthorizeSystem
import org.rundeck.core.auth.web.WebDefaultParameterNamesMapper
import rundeck.Execution
import rundeck.LogFileStorageRequest
import rundeck.UtilityTagLib
import rundeck.codecs.AnsiColorCodec
import rundeck.codecs.AnsiColorStripCodec
import rundeck.codecs.HTMLElementCodec
import rundeck.services.*
import rundeck.services.logging.ExecutionLogReader
import rundeck.services.logging.WorkflowStateFileLoader
import spock.lang.Specification
import spock.lang.Unroll

import groovy.json.JsonSlurper

import javax.security.auth.Subject
import jakarta.servlet.http.HttpServletResponse
import java.lang.annotation.Annotation
import java.text.SimpleDateFormat
/**
 * Created by greg on 1/6/16.
 */
class ExecutionControllerSpec extends Specification implements ControllerUnitTest<ExecutionController>, DataTest {

    def setupSpec() { mockDomains(Execution, LogFileStorageRequest) }

    def setup() {
        mockCodec(AnsiColorCodec)
        mockCodec(HTMLElementCodec)
        mockCodec(JSONCodec)
        controller.rundeckWebDefaultParameterNamesMapper=Mock(WebDefaultParameterNamesMapper)
        controller.rundeckExceptionHandler=Mock(WebExceptionHandler)
        controller.featureService = Mock(FeatureService)
    }
    def "api execution query no project"() {
        setup:
        def query = new ExecutionQuery()
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.executionService = Mock(ExecutionService)
        when:
        def result = controller.apiExecutionsQueryv14(query)
        then:
        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.apiService.renderErrorFormat(_, [status: HttpServletResponse.SC_BAD_REQUEST,
                                                        code  : "api.error.parameter.required",
                                                        args  : ['project']]
        )

    }
    def "api execution query project dne"() {
        setup:
        def query = new ExecutionQuery()
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.executionService = Mock(ExecutionService)
        params.project='test'
        when:
        def result = controller.apiExecutionsQueryv14(query)
        then:
        1 * controller.apiService.requireApi(_, _) >> true
        1 * controller.frameworkService.existsFrameworkProject('test') >> false
        1 * controller.apiService.requireExists(_, false,['Project','test'])>>false
        0 * controller.executionService.queryExecutions(*_)

    }

    def "api execution no existing execution"() {
        given:
        messageSource.addMessage("api.error.item.doesnotexist",Locale.ENGLISH,"{0} does not exist: {1}")
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        controller.frameworkService = Mock(FrameworkService) {
            0 * _(*_)
        }

        controller.apiService = Mock(ApiService) {
            requireApi(*_) >> true
            0 * _(*_)
        }
        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_,_)>>Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  { throw new NotFound('Execution', '-999') }
            }
        }
        when:
        params.id = "-999"
        params.project = "asdf"
        request.api_version = 21
        response.format = 'json'
        controller.apiExecutionOutput()
        then:
            1 * controller.rundeckExceptionHandler.handleException(_,_,_ as NotFound)

    }

    @Unroll()
    def "api execution query, #format format and v14"() {
        setup:
        def query = new ExecutionQuery()
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        controller.executionService = Mock(ExecutionService)
        controller.configurationService=Mock(ConfigurationService){
            _ * getInteger(_, _) >> { it[1] }
        }
        when:
        params.project = 'test'
        request.api_version = 14
        response.format = format
        def result = controller.apiExecutionsQueryv14(query)
        then:
        1 * controller.apiService.requireApi(_, _) >> true
        0 * controller.apiService.renderErrorFormat(_, [status: HttpServletResponse.SC_BAD_REQUEST,
                                                        code  : "api.error.parameter.required",
                                                        args  : ['project']]
        )
        1 * controller.frameworkService.existsFrameworkProject('test') >> true
        1 * controller.apiService.requireExists(_,true,['Project','test']) >> true
        1 * controller.rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(_, 'test')

        1 * controller.executionService.queryExecutions(query, 0, 20) >> [result: [], total: 1]
        1 * controller.rundeckAuthContextProcessor.filterAuthorizedProjectExecutionsAny(_, [], [AuthConstants.ACTION_READ, AuthConstants.ACTION_VIEW, AuthConstants.VIEW_HISTORY]) >> []
        respondJson * controller.executionService.respondExecutionsJson(_, _, [], [total: 1, offset: 0, max: 20],_)
        respondXml * controller.executionService.respondExecutionsXml(_, _, [], [total: 1, offset: 0, max: 20])

        where:

        format | respondJson | respondXml
        'json' | 1           | 0
        'all'  | 1           | 0
    }

    def "api execution query, parse recentFilter param"() {
        setup:
        def query = new ExecutionQuery()
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)

        controller.executionService = Mock(ExecutionService)
        controller.configurationService=Mock(ConfigurationService){
            _ * getInteger(_, _) >> { it[1] }
        }
        when:
        params.project = 'test'
        request.api_version = 14
        query.recentFilter = '1d'
        def result = controller.apiExecutionsQueryv14(query)
        then:
        query.doendafterFilter
        !query.doendbeforeFilter
        !query.dostartafterFilter
        !query.dostartbeforeFilter
        null != query.endafterFilter
        null == query.endbeforeFilter
        null == query.startafterFilter
        null == query.startbeforeFilter

        1 * controller.apiService.requireApi(_, _) >> true

        1 * controller.executionService.queryExecutions(query, 0, 20) >> [result: [], total: 1]
        1 * controller.rundeckAuthContextProcessor.filterAuthorizedProjectExecutionsAny(_, [], [AuthConstants.ACTION_READ, AuthConstants.ACTION_VIEW, AuthConstants.VIEW_HISTORY]) >> []
        1 * controller.frameworkService.existsFrameworkProject('test') >> true
        1 * controller.apiService.requireExists(_,true,['Project','test']) >> true
    }
    def "api execution query, parse olderFilter param"() {
        setup:
        def query = new ExecutionQuery()
        controller.apiService = Mock(ApiService)
        controller.frameworkService = Mock(FrameworkService)
        controller.executionService = Mock(ExecutionService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)
        controller.configurationService=Mock(ConfigurationService){
            _ * getInteger(_, _) >> { it[1] }
        }
        when:
        params.project = 'test'
        request.api_version = 14
        params.olderFilter = '1d'
        def result = controller.apiExecutionsQueryv14(query)
        then:
        !query.doendafterFilter
        query.doendbeforeFilter
        !query.dostartafterFilter
        !query.dostartbeforeFilter
        null == query.endafterFilter
        null != query.endbeforeFilter
        null == query.startafterFilter
        null == query.startbeforeFilter

        1 * controller.apiService.requireApi(_, _) >> true

        1 * controller.executionService.queryExecutions(query, 0, 20) >> [result: [], total: 1]
        1 * controller.rundeckAuthContextProcessor.filterAuthorizedProjectExecutionsAny(_, [], [AuthConstants.ACTION_READ, AuthConstants.ACTION_VIEW, AuthConstants.VIEW_HISTORY]) >> []

        1 * controller.frameworkService.existsFrameworkProject('test') >> true
        1 * controller.apiService.requireExists(_,true,['Project','test']) >> true
    }

    class TestReader implements StreamingLogReader {
        List<LogEvent> logs;
        int index = -1;

        @Override
        void openStream(Long offset) throws IOException {
            index = offset;
        }

        @Override
        long getTotalSize() {
            return logs.size()
        }

        @Override
        Date getLastModified() {
            return null
        }

        @Override
        void close() throws IOException {
            index = -1
        }

        @Override
        boolean isComplete() {
            return index > logs.size()
        }

        @Override
        long getOffset() {
            return index
        }

        @Override
        boolean hasNext() {
            return index < logs.size()
        }

        @Override
        LogEvent next() {
            return logs[index++]
        }

        @Override
        void remove() {

        }
    }

    @Unroll
    def "render output escapes html"() {
        given:
        def assetTaglib = mockTagLib(AssetMethodTagLib)
        assetTaglib.assetProcessorService = Mock(AssetProcessorService) {
            assetBaseUrl(*_) >> ''
            getAssetPath(*_) >> ''
        }

        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null
        controller.frameworkService = Mock(FrameworkService) {
            getRundeckFramework() >> Mock(Framework)
        }
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
        reader.reader = new TestReader(logs:
                                               [
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: new Date(),
                                                               message: message,
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                               ]
        )

            controller.frameworkService = Mock(FrameworkService){
            }

            session.subject = new Subject()
            controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
                1 * execution(_, _) >> Mock(AuthorizingExecution) {
                    1 * getResource() >> e1
                }
            }
        when:
        params.id = e1.id.toString()
        controller.renderOutput()
        def ostring = response.contentAsString
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        ostring.contains(output)


        where:
        message                                            | output
        'a simple message'                                 | 'a simple message'
        'a simple <script>alert("hi");</script> message'           | 'a simple &lt;script&gt;alert(&quot;hi&quot;);&lt;/script&gt; message'
        'ansi sequence \033[31mred\033[0m now normal'      |
                'ansi sequence <span class="ansi-fg-red">red</span> now normal'
        '<script>alert("hi");</script> \033[31mred\033[0m' |
                '&lt;script&gt;alert(&quot;hi&quot;);&lt;/script&gt; <span class="ansi-fg-red">red</span>'
    }

    def "render output does not escape html with meta 'no-strip'"() {
        given:
        def assetTaglib = mockTagLib(AssetMethodTagLib)
        assetTaglib.assetProcessorService = Mock(AssetProcessorService) {
            assetBaseUrl(*_) >> ''
            getAssetPath(*_) >> ''
        }

        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null

        controller.metaClass.convertContentDataType = { final Object input, final String inputDataType, Map<String,String> meta, final String outputType, String projectName -> message }
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService) {
            getBoolean('gui.execution.logs.renderConvertedContent',true) >> true
        }
        def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
        reader.reader = new TestReader(logs:
                                               [
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: new Date(),
                                                               message: message,
                                                               metadata: ["content-meta:no-strip":"true","content-data-type":"text/html"],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                               ]
        )

            controller.frameworkService = Mock(FrameworkService){
                getRundeckFramework() >> Mock(Framework) {
                    hasProperty(AppConstants.FRAMEWORK_OUTPUT_ALLOW_UNSANITIZED) >> true
                    getProperty(AppConstants.FRAMEWORK_OUTPUT_ALLOW_UNSANITIZED) >> 'true'
                    getProjectManager() >> Mock(ProjectManager) {
                        loadProjectConfig("test1") >> Mock(IRundeckProjectConfig) {
                            hasProperty(AppConstants.PROJECT_OUTPUT_ALLOW_UNSANITIZED) >> true
                            getProperty(AppConstants.PROJECT_OUTPUT_ALLOW_UNSANITIZED) >> 'true'
                        }
                    }
                }
            }
            session.subject = new Subject()
            controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
                1 * execution(_, _) >> Mock(AuthorizingExecution) {
                    1 * getResource() >> e1
                }
            }

        when:
        params.id = e1.id.toString()
        params.convertContent = "true"
        controller.renderOutput()
        def ostring = response.contentAsString
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        ostring.contains(output)


        where:
        message                                            | output
        'a simple message'                                 | 'a simple message'
        'a simple <script>alert("hi");</script> message'   | 'a simple <script>alert("hi");</script> message'
        '<style>.mystyle { font-weight: bold; }</style><div class="mystyle">Test</div>'   | '<style>.mystyle { font-weight: bold; }</style><div class="mystyle">Test</div>'
    }

    def "tail exec output maxlines param"() {
        given:
            def assetTaglib = mockTagLib(AssetMethodTagLib)
            assetTaglib.assetProcessorService = Mock(AssetProcessorService) {
                assetBaseUrl(*_) >> ''
                getAssetPath(*_) >> ''
            }

            Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

            )
            e1.save() != null
            controller.loggingService = Mock(LoggingService)
            controller.configurationService = Mock(ConfigurationService)
            controller.apiService = Mock(ApiService)
            controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
            reader.reader = new TestReader(
                logs:
                    [
                        new DefaultLogEvent(
                            eventType: LogUtil.EVENT_TYPE_LOG,
                            datetime: new Date(),
                            message: 'message1',
                            metadata: [:],
                            loglevel: LogLevel.NORMAL
                        ),
                        new DefaultLogEvent(
                            eventType: LogUtil.EVENT_TYPE_LOG,
                            datetime: new Date(),
                            message: 'message2',
                            metadata: [:],
                            loglevel: LogLevel.NORMAL
                        ),
                        new DefaultLogEvent(
                            eventType: LogUtil.EVENT_TYPE_LOG,
                            datetime: new Date(),
                            message: 'message3',
                            metadata: [:],
                            loglevel: LogLevel.NORMAL
                        ),
                    ]
            )
            session.subject = new Subject()
            controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
                1 * execution(_,_)>>Mock(AuthorizingExecution){
                    1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

                }
            }
        when:
            params.id = e1.id.toString()
            params.maxlines = maxlines
            request.addHeader('accept', 'text/plain')
            controller.tailExecutionOutput()
        then:
            rescount == response.text.readLines().size()

            1 * controller.loggingService.getLogReader(e1) >> reader

        where:
            maxlines | rescount
            '0'      | 3
            '1'      | 1
            '2'      | 2
            '3'      | 3
            '-1'     | 3
            'asdf'   | 3
    }

    def "tail exec output drops client loghtml and still renders ansi"() {
        given:
            mockCodec(AnsiColorStripCodec)
            def assetTaglib = mockTagLib(AssetMethodTagLib)
            assetTaglib.assetProcessorService = Mock(AssetProcessorService) {
                assetBaseUrl(*_) >> ''
                getAssetPath(*_) >> ''
            }
            mockTagLib(UtilityTagLib)

            Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'
            )
            e1.save() != null
            controller.loggingService = Mock(LoggingService)
            controller.configurationService = Mock(ConfigurationService) {
                getBoolean('gui.execution.logs.renderConvertedContent', true) >> false
            }
            controller.apiService = Mock(ApiService)
            controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
            reader.reader = new TestReader(
                logs: [
                    new DefaultLogEvent(
                        eventType: LogUtil.EVENT_TYPE_LOG,
                        datetime: new Date(),
                        message: 'plain log line',
                        metadata: [
                            loghtml: '<img src=x>',
                            node: 'localhost',
                            'content-data-type': 'application/json',
                        ],
                        loglevel: LogLevel.NORMAL
                    ),
                    new DefaultLogEvent(
                        eventType: LogUtil.EVENT_TYPE_LOG,
                        datetime: new Date(),
                        message: '\u001B[31mERROR\u001B[0m',
                        metadata: [node: 'localhost'],
                        loglevel: LogLevel.NORMAL
                    ),
                ]
            )
            session.subject = new Subject()
            controller.rundeckAppAuthorizer = Mock(AppAuthorizer) {
                1 * execution(_, _) >> Mock(AuthorizingExecution) {
                    1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >> e1
                }
            }
        when:
            params.id = e1.id.toString()
            request.api_version = 43
            request.addHeader('accept', 'application/json')
            controller.tailExecutionOutput()
            def json = new JsonSlurper().parseText(response.text)
        then:
            1 * controller.loggingService.getLogReader(e1) >> reader
            json.entries.size() == 2
            json.entries[0].log == 'plain log line'
            json.entries[0].loghtml == null
            json.entries[0].metadata.node == 'localhost'
            json.entries[0].metadata['content-data-type'] == 'application/json'
            !json.entries[0].metadata.containsKey('loghtml')
            json.entries[1].log == 'ERROR'
            json.entries[1].loghtml.contains('ansi-fg-red')
            !json.entries[1].metadata.containsKey('loghtml')
    }

    def "withoutClientLogHtml removes loghtml and leaves the source map unchanged"() {
        given:
            def source = [node: 'localhost', loghtml: '<img src=x>', 'content-data-type': 'text/html']
        when:
            def result = controller.withoutClientLogHtml(source)
        then:
            !result.containsKey('loghtml')
            result.node == 'localhost'
            result['content-data-type'] == 'text/html'
            source.loghtml == '<img src=x>'
            controller.withoutClientLogHtml(null) == null
    }
    def "tail exec output 0 totsize should have 0 percentLoaded"() {
        given:
            def assetTaglib = mockTagLib(AssetMethodTagLib)
            assetTaglib.assetProcessorService = Mock(AssetProcessorService) {
                assetBaseUrl(*_) >> ''
                getAssetPath(*_) >> ''
            }

            Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

            )
            e1.save() != null
            controller.loggingService = Mock(LoggingService)
            controller.configurationService = Mock(ConfigurationService)
            controller.apiService = Mock(ApiService)
            controller.frameworkService = Mock(FrameworkService)
            controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor)
            def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
            reader.reader = new TestReader(logs: [])
            session.subject = new Subject()
            controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
                1 * execution(_,_)>>Mock(AuthorizingExecution){
                    1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

                }
            }
        when:
            params.id = e1.id.toString()
            params.maxlines = '500'
            request.addHeader('accept', 'text/json')
            controller.tailExecutionOutput()
        then:
            def result = response.json
            result.percentLoaded==0.0

            1 * controller.loggingService.getLogReader(e1) >> reader

    }
    def "tailExecutionOutput missing should cause NotFound exception"() {
        given:
            session.subject = new Subject()
            controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
                1 * execution(_,_)>>Mock(AuthorizingExecution){
                    1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >> {
                        throw new NotFound('execution','123')
                    }

                }
            }
        when:
            params.id = '123'
            controller.tailExecutionOutput()
        then:
            1 * controller.rundeckExceptionHandler.handleException(_,_,_ as NotFound)

    }

    /**
     * compacted=true, the log entries returned will include only the changed
     * attributes, and if only the "log" is changed, will produce only a string instead of a map.
     * an empty map means the same entries as previously, an null map entry means remove the previous
     * value.
     * @return
     */
    def "api execution output compacted json"() {
        given:

        def assetTaglib = mockTagLib(UtilityTagLib)
        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        controller.frameworkService = Mock(FrameworkService) {
            1 * isClusterModeEnabled()
            1 * isFrameworkProjectDisabled(_) >> false
            _ * getServerUUID()
            0 * _(*_)
        }

        controller.apiService = Mock(ApiService) {
            requireApi(*_) >> true
            0 * _(*_)
        }
        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_,_)>>Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

            }
        }
        def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
        def date1 = new Date(90000000)
        def sdf=new SimpleDateFormat('yyyy-MM-dd\'T\'HH:mm:ssXXX')
        sdf.timeZone=TimeZone.getTimeZone('GMT')
        def abstime=sdf.format(date1)
        def sdf2=new SimpleDateFormat('HH:mm:ss')
//        sdf2.timeZone=TimeZone.getTimeZone('GMT')
        def timestr=sdf2.format(date1)
        reader.reader = new TestReader(logs:
                                               [
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message1',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message2',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message2',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message3',
                                                               metadata: [stepctx: '1'],
                                                               loglevel: LogLevel.DEBUG
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message4',
                                                               metadata: [:],
                                                               loglevel: LogLevel.DEBUG
                                                       ),
                                               ]
        )
        when:
        params.id = e1.id.toString()
        params.compacted = 'true'
        request.api_version = 21
        response.format = 'json'
        controller.apiExecutionOutput()
        def json = response.json
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        json.compacted == true
        json.compactedAttr == 'log'
        json.entries.size() == 5
        json.entries[0] == [
                absolute_time: abstime,
                log          : 'message1',
                level        : 'NORMAL',
                time         : timestr,
        ]
        json.entries[1] == 'message2'
        json.entries[2] == [:]
        json.entries[3] == [log: 'message3', stepctx: '1', level: 'DEBUG']
        json.entries[4] == [log: 'message4', stepctx: null]

    }

    def "api execution output compacted json v59 entries always objects"() {
        given:

        mockTagLib(UtilityTagLib)
        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                dateEnded: new Date(),
                status: 'successful'

        )
        e1.save() != null
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        controller.frameworkService = Mock(FrameworkService) {
            1 * isClusterModeEnabled()
            1 * isFrameworkProjectDisabled(_) >> false
            _ * getServerUUID()
            0 * _(*_)
        }

        controller.apiService = Mock(ApiService) {
            requireApi(*_) >> true
            0 * _(*_)
        }
        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_,_)>>Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

            }
        }
        def reader = new ExecutionLogReader(state: ExecutionFileState.AVAILABLE)
        def date1 = new Date(90000000)
        def sdf=new SimpleDateFormat('yyyy-MM-dd\'T\'HH:mm:ssXXX')
        sdf.timeZone=TimeZone.getTimeZone('GMT')
        def abstime=sdf.format(date1)
        def sdf2=new SimpleDateFormat('HH:mm:ss')
        def timestr=sdf2.format(date1)
        reader.reader = new TestReader(logs:
                                               [
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: 'message1',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: '"quoted" message',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                                       new DefaultLogEvent(
                                                               eventType: LogUtil.EVENT_TYPE_LOG,
                                                               datetime: date1,
                                                               message: '"quoted" message',
                                                               metadata: [:],
                                                               loglevel: LogLevel.NORMAL
                                                       ),
                                               ]
        )
        when:
        params.id = e1.id.toString()
        params.compacted = 'true'
        request.api_version = 59
        response.format = 'json'
        controller.apiExecutionOutput()
        def json = response.json
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        json.compacted == true
        json.compactedAttr == 'log'
        json.entries.size() == 3
        json.entries[0].log == 'message1'
        json.entries[0].level == 'NORMAL'
        json.entries[0].time == timestr
        json.entries[0].absolute_time == abstime
        // V59: log-only change returns object, not bare string
        json.entries[1] instanceof Map
        json.entries[1].log == '"quoted" message'
        // identical to previous: empty object
        json.entries[2] == [:]

    }

    def "api execution log reader not found"() {
        given:
        messageSource.addMessage("execution.log.storage.state.NOT_FOUND",Locale.ENGLISH,"The Execution Log could not be found.")
        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                status: 'running'

        )
        e1.save() != null
        def reader = new ExecutionLogReader(state: ExecutionFileState.NOT_FOUND)
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        controller.frameworkService = Mock(FrameworkService) {
            1 * isClusterModeEnabled()
            1 * isFrameworkProjectDisabled(_) >> false
            _ * getServerUUID()
            0 * _(*_)
        }

        controller.apiService = Mock(ApiService) {
            requireApi(*_) >> true
            0 * _(*_)
        }
        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_,_)>>Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

            }
        }
        when:
        params.id = e1.id.toString()
        request.api_version = 21
        response.format = 'json'
        controller.apiExecutionOutput()
        def json = response.json
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        json.empty == true
        json.id == e1.id.toString()
        json.offset == "0"
        json.completed == false
        json.execCompleted == false
        json.hasFailedNodes == false
        json.execState == "running"
        json.message == "The Execution Log could not be found."

    }

    def "api execution log reader pending state"() {
        given:
        messageSource.addMessage("execution.log.storage.state.PENDING_REMOTE",Locale.ENGLISH,"Waiting for log output to become available...")
        Execution e1 = new Execution(
                project: 'test1',
                user: 'bob',
                dateStarted: new Date(),
                status: 'running'

        )
        e1.save() != null
        def reader = new ExecutionLogReader(state: ExecutionFileState.PENDING_REMOTE)
        controller.loggingService = Mock(LoggingService)
        controller.configurationService = Mock(ConfigurationService)
        controller.frameworkService = Mock(FrameworkService) {
            1 * isClusterModeEnabled()
            1 * isFrameworkProjectDisabled(_) >> false
            _ * getServerUUID()
            0 * _(*_)
        }

        controller.apiService = Mock(ApiService) {
            requireApi(*_) >> true
            0 * _(*_)
        }
        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_,_)>>Mock(AuthorizingExecution){
                1 * access(RundeckAccess.Execution.APP_READ_OR_VIEW) >>  e1

            }
        }
        when:
        params.id = e1.id.toString()
        request.api_version = 21
        response.format = 'json'
        controller.apiExecutionOutput()
        def json = response.json
        then:
        1 * controller.loggingService.getLogReader(e1) >> reader
        json.id == e1.id.toString()
        json.offset == "0"
        json.completed == false
        json.execCompleted == false
        json.hasFailedNodes == false
        json.execState == "running"
        json.message == "Pending"
        json.pending == "Waiting for log output to become available..."

    }

    @Unroll
    def "ajax exec node state with compression"() {
        given:
        Execution e1 = new Execution(
            project: 'test1',
            user: 'bob',
            dateStarted: new Date(),
            status: 'running'

        )
        e1.save() != null
        controller.frameworkService = Mock(FrameworkService)
        controller.workflowService = Mock(WorkflowService)
        controller.rundeckAuthContextProcessor=Mock(AppAuthContextProcessor)

        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_, _) >> Mock(AuthorizingExecution) {
                1 * getResource() >> e1
            }
        }

        when:
        if (acceptHeader) {
            request.addHeader('Accept-Encoding', acceptHeader)
        }
        request.addHeader('x-rundeck-ajax', 'true')
        params.id = e1.id.toString()
        params.node = 'anode'
        def result = controller.ajaxExecNodeState()

        then:
        response.header('Content-Encoding') == resultHeader
        controller.workflowService.requestStateSummary(_, _, _) >> new WorkflowStateFileLoader(
                state: ExecutionFileState.AVAILABLE,
                workflowState: [nodeSummaries: [anode: 'summaries'], nodeSteps: [anode: 'steps']]
        )

        where:
        acceptHeader | resultHeader
        'gzip'       | 'gzip'
        null         | null
    }

    @Unroll
    def "checkAllowUnsanitized"() {

        when:
        def prjCfg = Mock(IRundeckProjectConfig) {
            hasProperty(AppConstants.PROJECT_OUTPUT_ALLOW_UNSANITIZED) >> projectHasProp
            getProperty(AppConstants.PROJECT_OUTPUT_ALLOW_UNSANITIZED) >> project
        }
        def prjMgr = Mock(ProjectManager) {
            loadProjectConfig("proj1") >> prjCfg
        }
        def fwk = Mock(Framework) {
            hasProperty(AppConstants.FRAMEWORK_OUTPUT_ALLOW_UNSANITIZED) >> frameworkHasProp
            getProperty(AppConstants.FRAMEWORK_OUTPUT_ALLOW_UNSANITIZED) >> framework
            getProjectManager() >> prjMgr
        }
        controller.frameworkService = Mock(FrameworkService) {
            getRundeckFramework() >> fwk
        }
        boolean val = controller.checkAllowUnsanitized("proj1")

        then:
        val == expected

        where:
        frameworkHasProp | framework   | projectHasProp | project | expected
            false        | null        |  true          | "true"  | false
            true         | "true"      |  true          | "true"  | true
            true         | "false"     |  true          | "true"  | false
            true         | "false"     |  true          | "false" | false
            true         | "true"      |  true          | "false" | false
            true         | "true"      |  false         | null    | false

    }

    void "downloadOutput with no entries in log"(){

        setup:
        File tf1 = File.createTempFile("test.", "txt")
        tf1.deleteOnExit()
        def fos = new OutputStreamWriter(new FileOutputStream(tf1))
        fos << """^text/x-rundeck-log-v2.0^
^2019-07-09T12:56:35Z|stepbegin||{node=server-node|step=1|stepctx=1|user=admin}|^
^2019-07-09T12:56:35Z|nodebegin||{node=remote-node|step=1|stepctx=1|user=remote}|^
^2019-07-09T12:56:45Z|nodeend||{node=remote-node|step=1|stepctx=1|user=remote}|^
^2019-07-09T12:56:45Z|stepend||{node=server-node|step=1|stepctx=1|user=admin}|^
^END^"""
        fos.close()

        Execution e1 = new Execution(outputfilepath: tf1.absolutePath,project:'test1',user:'bob',dateStarted: new Date())
        e1.save()
        controller.loggingService = Mock(LoggingService) {
            getLogReader(_) >> new ExecutionLogReader(state: ExecutionFileState.AVAILABLE, reader: new FSStreamingLogReader(tf1, "UTF-8", new RundeckLogFormat()))
        }
        controller.frameworkService = Mock(FrameworkService) {
            getFrameworkPropertyResolver(_,_) >> null
        }

        session.subject = new Subject()
        controller.rundeckAppAuthorizer=Mock(AppAuthorizer){
            1 * execution(_, _) >> Mock(AuthorizingExecution) {
                1 * getResource() >> e1
            }
        }
        when:
        params.id = e1.id.toString()
        params.formatted = 'true'
        params.timeZone = 'GMT'

        controller.downloadOutput()

        then:
        response.text == "No output"
    }

    def "apiExecutionAbort rejects GET to prevent cross-site execution control"() {
        when: "the abort endpoint is called with GET"
        request.method = 'GET'
        params.id = '1'
        controller.apiExecutionAbort()

        then: "the request is rejected as method not allowed"
        response.status == 405
    }

    private <T extends Annotation> T getControllerMethodAnnotation(String name, Class<T> clazz) {
        artefactInstance.getClass().getDeclaredMethods().find { it.name == name }.getAnnotation(clazz)
    }

    @Unroll
    def "RdAuthorizeExecution required #access for endpoint #endpoint"() {
        when:
            def result = getControllerMethodAnnotation(endpoint, RdAuthorizeExecution)
        then:
            result!=null
            result.value() == access
        where:
            endpoint                 | access
            'mail'                   | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'downloadOutput'         | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'renderOutput'           | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'show'                   | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'followFragment'         | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'ajaxExecNodeState'      | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'apiExecution'           | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'apiExecutionState'      | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
            'apiExecutionAbort'      | RundeckAccess.Execution.AUTH_APP_KILL
            'apiExecutionInputFiles' | RundeckAccess.Execution.AUTH_APP_READ_OR_VIEW
    }

    @Unroll
    def "RdAuthorizeAdhoc required #access for endpoint #endpoint"() {
        when:
            def result = getControllerMethodAnnotation(endpoint, RdAuthorizeAdhoc)
        then:
            result!=null
            result.value() == access
        where:
            endpoint                 | access
            'adhocHistoryAjax'       | RundeckAccess.General.AUTH_APP_READ
    }

    @Unroll
    def "RdAuthorizeProject required #access for endpoint #endpoint"() {
        when:
            def result = getControllerMethodAnnotation(endpoint, RdAuthorizeProject)
        then:
            result.value() == access
        where:
            endpoint             | access
            'delete'             | RundeckAccess.Project.AUTH_APP_DELETE_EXECUTION
            'bulkDelete'         | RundeckAccess.Project.AUTH_APP_DELETE_EXECUTION
    }

    @Unroll
    def "RdAuthorizeSystem required #access for endpoint #endpoint"() {
        when:
            def result = getControllerMethodAnnotation(endpoint, RdAuthorizeSystem)
        then:
            result.value() == access
        where:
            endpoint                  | access
            'apiExecutionModeActive'  | RundeckAccess.System.AUTH_ADMIN_ENABLE_EXECUTION
            'apiExecutionModePassive' | RundeckAccess.System.AUTH_ADMIN_DISABLE_EXECUTION
            'apiExecutionModeStatus'  | RundeckAccess.System.AUTH_READ_OR_ANY_ADMIN
    }

    @Unroll
    def "api #endpoint authorized"() {
        given:

            session.subject = new Subject()

            controller.apiService = Mock(ApiService)
            controller.executionService = Mock(ExecutionService)
            request.method = 'POST'
        when:
            controller."$endpoint"()
        then:
            1 * controller.apiService.requireApi(_, _) >> true
            1 * controller.executionService.setExecutionsAreActive(active)
        where:
            active | endpoint
            true   | 'apiExecutionModeActive'
            false  | 'apiExecutionModePassive'
    }



    /**
     * The generic execution list does not exclude ad hoc steps; the type exclusion is an internal-only
     * filter, so a value bound from the request is ignored.
     */
    private void wireQueryCollaborators() {
        controller.apiService = Mock(ApiService) {
            _ * requireApi(_, _) >> true
            _ * requireExists(_, _, _) >> true
        }
        controller.frameworkService = Mock(FrameworkService) {
            _ * existsFrameworkProject('test') >> true
        }
        controller.rundeckAuthContextProcessor = Mock(AppAuthContextProcessor) {
            _ * filterAuthorizedProjectExecutionsAny(_, _, _) >> []
        }
        controller.executionService = Mock(ExecutionService) {
            _ * queryExecutions(_, _, _) >> [result: [], total: 0]
            _ * respondExecutionsJson(_, _, _, _, _) >> null
        }
        controller.configurationService = Mock(ConfigurationService) {
            _ * getInteger(_, _) >> { it[1] }
        }
    }

    def "api execution query no longer excludes adhoc-step by default"() {
        given:
        def query = new ExecutionQuery()
        wireQueryCollaborators()

        when: 'ad-hoc-step executions are listed like any other type and gated per-row by the authorization filter'
        params.project = 'test'
        request.api_version = 60
        controller.apiExecutionsQueryv14(query)

        then: 'nothing is excluded by type'
        query.excludeExecutionTypeFilter == null
    }

    def "api execution query ignores a caller-supplied exclusion"() {
        given:
        def query = new ExecutionQuery(excludeExecutionTypeFilter: [ExecutionTypes.USER])
        wireQueryCollaborators()

        when:
        params.project = 'test'
        request.api_version = 60
        controller.apiExecutionsQueryv14(query)

        then: 'the filter is not part of the API contract'
        query.excludeExecutionTypeFilter == null
    }
}
