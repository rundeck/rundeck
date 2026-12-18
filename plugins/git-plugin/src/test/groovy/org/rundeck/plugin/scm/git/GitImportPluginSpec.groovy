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

package org.rundeck.plugin.scm.git

import com.dtolabs.rundeck.core.storage.StorageTreeImpl
import com.dtolabs.rundeck.plugins.scm.ImportResult
import com.dtolabs.rundeck.plugins.scm.ImportSynchState
import com.dtolabs.rundeck.plugins.scm.JobChangeEvent
import com.dtolabs.rundeck.plugins.scm.JobImporter
import com.dtolabs.rundeck.plugins.scm.JobScmReference
import com.dtolabs.rundeck.plugins.scm.JobSerializer
import com.dtolabs.rundeck.plugins.scm.ScmOperationContext
import com.dtolabs.rundeck.plugins.scm.ScmPluginException
import com.dtolabs.rundeck.plugins.scm.ScmUserInfo
import com.dtolabs.rundeck.plugins.scm.SynchState
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.merge.MergeStrategy
import org.eclipse.jgit.util.FileUtils
import org.eclipse.jgit.util.SystemReader
import org.rundeck.plugin.scm.git.config.Common
import org.rundeck.plugin.scm.git.config.Config
import org.rundeck.plugin.scm.git.config.Import
import spock.lang.Specification

/**
 * Created by greg on 9/19/16.
 */
class GitImportPluginSpec extends Specification {
    File tempdir

    def setup() {
        tempdir = File.createTempFile("GitImportPluginSpec", "-test")
        tempdir.delete()
        SystemReader.setInstance(new TestSystemReader())
    }

    def cleanup() {
        if (tempdir.exists()) {
            FileUtils.delete(tempdir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)
        }
    }

    static Import createTestConfig(File gitdir, File origindir, Map<String, String> override = [:]) {
        Map<String, String> input = [
                dir                  : gitdir.absolutePath,
                pathTemplate         : '${job.group}${job.name}-${job.id}.xml',
                branch               : 'master',
                format               : 'xml',
                strictHostKeyChecking: 'yes',
                url                  : origindir.absolutePath,
                useFilePattern       : 'true',
                filePattern          : '.*\\.xml',
                importUuidBehavior   : 'preserve'

        ] + override
        def config = Config.create(Import, input)
        config
    }

    def "get job status unimported job"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)

        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [:]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
        }

        when:
        def status = plugin.getJobStatus(job, null)


        then:
        status.synchState == ImportSynchState.IMPORT_NEEDED
    }

    def "get job status clean job"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)

        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        def status = plugin.getJobStatus(job, null)


        then:
        status.synchState == ImportSynchState.CLEAN
    }

    def "Check if the user has permission to the ssh or password configured for the integration"() {
        given:
        def scmUserInfo = Mock(ScmUserInfo)
        def storageTree = Mock(StorageTreeImpl){
            it.hasPath(_) >> userAccess
        }
        def scmOperationContext = Mock(ScmOperationContext){
            getStorageTree() >> storageTree
            getUserInfo() >> scmUserInfo
        }
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)

        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        def common = Mock(Common){
            getSshPrivateKeyPath() >> 'keys/test'
            getGitPasswordPath() >> 'keys/password'
        }
        plugin.setCommonConfig(common)
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        hasAccess = plugin.userHasAccessToKeyOrPassword(scmOperationContext)

        then:
        hasAccess !== null

        where:
        userAccess | hasAccess
        true       | true
        false      | false
    }

    /**
     * Repo
     */
    def "get job status previously imported different new repo"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)

        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: 'xyzwrong', url: wrongurl]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
        }

        when:
        def status = plugin.getJobStatus(job, null)


        then:
        status.synchState == ImportSynchState.IMPORT_NEEDED

        where:
        wrongurl  | _
        'invalid' | _
        null      | _

    }

    def "get status on deleted jobs"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)


        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        plugin.jobStateMap['0001'] = ['synch':'DELETE_NEEDED','path':'job/xy-0001.xml']

        when:
        def ret = plugin.getTrackedItemsForAction(actionId)

        then:
        ret
        ret.size()==1

        where:
        actionId      | _
        'import-all'  | _
        'import-jobs' | _
    }

    def "get tracked items should assignee jobId"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)


        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        plugin.jobStateMap['0001'] = ['synch':'DELETE_NEEDED','path':'job/xy-0001.xml']

        when:
        def ret = plugin.getTrackedItemsForAction("import-jobs")

        then:
        ret
        ret.size()==1
        ret[0].jobId=='0001'
    }

    /**
     * Verifies that callers hold the synchronized-map monitor while creating an iterable view.
     */
    def "get tracked items safely snapshots job state before iteration"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })
        plugin.jobStateMap = new MonitorCheckedMap<String, Map>()
        synchronized (plugin.jobStateMap) {
            plugin.jobStateMap['0001'] = ['synch': 'DELETE_NEEDED', 'path': 'job/xy-0001.xml']
        }

        when:
        def ret = plugin.getTrackedItemsForAction('import-jobs')

        then:
        ret*.jobId == ['0001']
    }

    /**
     * Verifies that status calculation reuses one stable job-state value during loader updates.
     */
    def "get status safely reuses snapshot when live job state disappears"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'test')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })
        plugin.jobStateMap = new DisappearingEntryMap<String, Map>()
        plugin.jobStateMap['123'] = ['synch': ImportSynchState.CLEAN, 'path': 'job1-123.xml']
        plugin.importTracker.trackJobAtPath(
                Stub(JobScmReference) {
                    getId() >> '123'
                    getScmImportMetadata() >> [:]
                },
                'job1-123.xml'
        )

        when:
        def status = plugin.getStatusInternal(Mock(ScmOperationContext), false)

        then:
        status.importNeeded == 0
    }

    def "job deletion removes cached state and tracking"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> 'GitImportPluginSpec'
        })
        def job = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getScmImportMetadata() >> [commitId: 'abc']
        }
        plugin.jobStateMap['123'] = [
                synch: ImportSynchState.DELETE_NEEDED,
                path: 'job1-123.xml'
        ]
        plugin.importTracker.trackJobAtPath(job, 'job1-123.xml')
        JobChangeEvent event = Stub(JobChangeEvent) {
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
            getOriginalJobReference() >> job
        }

        when:
        plugin.jobChanged(event, job)

        then:
        !plugin.jobStateMap.containsKey('123')
        plugin.importTracker.trackedPaths().empty
        plugin.importTracker.trackedPath('123') == null
    }

    def "local reconciliation removes stale jobs and preserves current jobs"() {
        given:
        def plugin = new GitImportPlugin(Mock(Import), [])
        def currentJob = Stub(JobScmReference) {
            getId() >> 'current-job'
            getScmImportMetadata() >> [commitId: 'current-commit']
        }
        def deletedJob = Stub(JobScmReference) {
            getId() >> 'deleted-job'
            getScmImportMetadata() >> [commitId: 'deleted-commit']
        }
        plugin.jobStateMap['current-job'] = [synch: ImportSynchState.CLEAN, path: 'current.xml']
        plugin.jobStateMap['deleted-job'] = [synch: ImportSynchState.DELETE_NEEDED, path: 'deleted.xml']
        plugin.importTracker.trackJobAtPath(currentJob, 'current.xml')
        plugin.importTracker.trackJobAtPath(deletedJob, 'deleted.xml')

        when:
        plugin.reconcileJobState(['current-job'] as Set<String>)

        then:
        plugin.jobStateMap.keySet() == ['current-job'] as Set
        plugin.importTracker.trackedPaths() == ['current.xml'] as Set
        plugin.importTracker.trackedPath('current-job') == 'current.xml'
        plugin.importTracker.trackedPath('deleted-job') == null
    }

    def "perform pull on clean state withouth npe"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)


        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }

        JobImporter importer = Mock(JobImporter)
        List<String> selectedPaths = []
        Map<String, String> input = [:]

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)

        when:
        def ret = plugin.scmImport(context, actionId,
         importer,
        selectedPaths,
        input)

        then:
        ret != null
        ret.success

        where:
        actionId      | _
        'remote-pull' | _
    }

    def "project import status during the bulk-init LOADING window reports loading instead of failing to cast"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def context = Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.initJobsStatus([Stub(JobScmReference) { getId() >> '123'; getVersion() >> 1L }])

        when:
        def status = plugin.getStatus(context)
        def available = plugin.actionsAvailableForContext(context, status)

        then: "an import-compatible status, flagged as loading, with no actions offered yet"
        noExceptionThrown()
        status instanceof GitImportSynchState
        status.loading
        status.state == ImportSynchState.UNKNOWN
        available == null
    }

    def "getStatusInternal no action needed"(){
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.importTracker = Mock(ImportTracker){
            trackedPaths() >> ['job1-1234.xml']
            getTrackedJobIds() >> ['job1-12345.xml':'1234']
            trackedCommit('job1-1234.xml') >> '123123'
        }

        when:
        def result = plugin.getStatusInternal(context, false)
        then:
        result.state == ImportSynchState.CLEAN
    }

    def "getStatusInternal import needed"(){
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.importTracker = Mock(ImportTracker){
            trackedPaths() >> ['job1-123.xml']
            getTrackedCommits() >> ['job1-123.xml' : '123123']
        }
        plugin.jobStateMap["123"] = [
                "synch": ImportSynchState.IMPORT_NEEDED,
                "path": "job1-123.xml"
        ]

        when:
        def result = plugin.getStatusInternal(context, false)
        then:
        result.state == ImportSynchState.IMPORT_NEEDED
    }

    def "getStatusInternal delete needed"(){
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.importTracker = Mock(ImportTracker){
            trackedPaths() >> ['job1-1231.xml']
            getTrackedCommits() >> ['job1-123.xml' : '123123']
            getTrackedJobIds() >> ['123123':'123123.xml']
        }
        when:
        def result = plugin.getStatusInternal(context, false)
        then:
        result.state == ImportSynchState.DELETE_NEEDED
    }

    def "getStatusInternal import needed for job mod"(){
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-1234.xml', 'blah')
        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.jobStateMap['1234'] = ['synch':'MODIFIED','path':'job1-1234.xml']
        plugin.importTracker = Mock(ImportTracker){
            trackedPaths() >> ['job1-1234.xml']
            getTrackedCommits() >> ['job1-1234.xml' : '123123']
            getTrackedJobIds() >> ['job1-1234.xml':'1234']
        }
        plugin.jobStateMap["123123"] = [
                "synch": ImportSynchState.IMPORT_NEEDED,
                "path": "job1-1234.xml"
        ]
        when:
        def result = plugin.getStatusInternal(context, false)
        then:
        result.message == '1 file(s) need to be imported'
        result.importNeeded == 1
        result.state == ImportSynchState.IMPORT_NEEDED
    }

    def "perform import renamed job"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        def actionId = "import-jobs"
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'test/job-123.xml', 'blah')
        git.close()

        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }

        JobImporter importer = Mock(JobImporter)
        List<String> selectedPaths = ["test/job-123.xml"]
        List<String> deletePaths = []

        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> ["commitId":commit.name]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
        }

        def renamedTracker = new RenameTracker<>()
        renamedTracker.trackItem('job-123.xml','test/job-123.xml')

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)
        plugin.importTracker = Mock(ImportTracker){
            trackedPaths() >> ['test/job-123.xml']
            getTrackedCommits() >> ['test/job-123.xml' : '123']
            getTrackedJobIds() >> ['test/job-123.xml':'123']
            getRenamedTrackedItems() >>renamedTracker
        }

        when:
        def ret = plugin.scmImport(context, actionId,
                importer,
                selectedPaths,
                deletePaths,
                [:]
        )

        then:

        0*importer.deleteJob(projectName, "123")>>Mock(ImportResult){
            isSuccessful()>>true
        }

        then:
        1*importer.importFromStream(_,_,_,_,_)>>Mock(ImportResult){
            isSuccessful()>>true
            getJob()>>job
        }

        then:
        plugin.jobStateMap["123"]!=null
        plugin.jobStateMap["123"]["synch"]!= ImportSynchState.CLEAN
        ret != null
        ret.success
    }

    def "an oversized blob for one selected job does not abort importing the others in the same batch (#order)"() {
        given: "two selected jobs, one backed by a blob over the 100MB import guard"
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        def actionId = "import-jobs"
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, validPath, 'blah')
        def oversizedFile = new File(origindir, oversizedPath)
        //sparse file: reports the real size to JGit without writing real content to disk
        new RandomAccessFile(oversizedFile, 'rw').withCloseable {
            it.setLength(GitUtil.MAX_BLOB_SIZE + 1)
        }
        git.add().addFilepattern(oversizedPath).call()
        git.commit().setOnly(oversizedPath).setMessage('add oversized job file').setCommitter(
                'test user1', 'test@example.com'
        ).call()
        git.close()

        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }

        JobImporter importer = Mock(JobImporter)
        List<String> selectedPaths = [validPath, oversizedPath]

        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> ["commitId": commit.name]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
        }

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)

        when:
        def ret = plugin.scmImport(context, actionId, importer, selectedPaths, [], [:])

        then: "only the valid job is actually imported"
        1 * importer.importFromStream(_, _, _, _, _) >> Mock(ImportResult) {
            isSuccessful() >> true
            getJob() >> job
        }

        then: "the batch is reported as failed overall, but the valid job still got imported and refreshed"
        !ret.success
        ret.extendedMessage.contains(oversizedPath)
        ret.extendedMessage.contains('too large')
        plugin.jobStateMap["123"] != null
    

        where: "the walk is alphabetical, so this covers a failure before and after a success (a later success must not reset the batch result)"
        order                      | validPath      | oversizedPath
        'oversized after valid'    | 'job1-123.xml' | 'job2-456.xml'
        'oversized before valid'   | 'job2-456.xml' | 'job1-123.xml'
    }

    def "get job status IMPORT_NEEDED when job is renamed"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)

        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        def commit2 = GitExportPluginSpec.addCommitFile(origindir, git, 'job2-234.xml', 'blah 222')
        def commit3 = GitExportPluginSpec.addCommitFile(origindir, git, 'job2-234.xml', 'blah 333')
        def commit4 = GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')
        def commit5 = GitExportPluginSpec.addCommitFile(origindir, git, 'job2-234.xml', 'blah 4444')

        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        def status = plugin.getJobStatus(job, null)


        then:
        status.synchState == ImportSynchState.IMPORT_NEEDED
        plugin.importTracker.renamedTrackedItems !=null
        plugin.importTracker.renamedTrackedItems.wasRenamed('job1-123.xml')
        plugin.importTracker.renamedTrackedItems.originalValue('job1-rename-123.xml') == 'job1-123.xml'
    }

    def "getStatusInternal import needed job renamed"(){
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        def commit4 = GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')

        git.close()
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)

        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        plugin.getJobStatus(job, null)

        when:
        def result = plugin.getStatusInternal(context, false)
        then:
        result.state == ImportSynchState.IMPORT_NEEDED
        result.message == "1 file(s) were renamed"
    }

    def "get job status renamed job"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        def commit4 = GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        def status = plugin.getJobStatus(job, null)

        then:
        status.synchState == ImportSynchState.IMPORT_NEEDED
        status.jobRenamed != null
        status.jobRenamed.renamedPath == "job1-rename-123.xml"
    }

    def "getFileDiff deletes its temp serialization file even on the not-found early return"() {
        given: "a job whose path has no commit history, so getFileDiff hits the early" +
                " not-found return before reaching its own temp.delete() in the finally block" +
                " would otherwise be skipped if that early return bypassed it"
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })

        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [:]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getJobSerializer() >> Mock(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }

        def tempPrefix = "${GitImportPlugin.class.name}-serializeTemp"
        def tmpDir = new File(System.getProperty('java.io.tmpdir'))
        def before = (tmpDir.listFiles() ?: ([] as File[])).findAll { it.name.startsWith(tempPrefix) }

        when:
        def status = plugin.getFileDiff(job, null)

        then:
        status != null
        status.newNotFound
        def after = (tmpDir.listFiles() ?: ([] as File[])).findAll { it.name.startsWith(tempPrefix) }
        after.size() == before.size()
    }

    def "get diff status renamed job"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        def commit4 = GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        )
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(_, !null, _, _) >> { args ->
                args[1].write('data'.bytes)
            }
        }

        plugin.getJobStatus(job, null)

        when:
        def status = plugin.getFileDiff(job, null)

        then:
        status != null
        status.incomingCommit != null
        status.content !=null
    }

    def "jobRenamed survives consecutive status reads once the job is tracked at its renamed path"() {
        given: "a rename A->B that a first status read detects and records"
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> projectName })
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        def first = plugin.getJobStatus(job, null)
        def second = plugin.getJobStatus(job, null)

        then: "the rename is still reported on the second read, not just the first"
        first.jobRenamed?.renamedPath == 'job1-rename-123.xml'
        second.jobRenamed?.renamedPath == 'job1-rename-123.xml'
    }

    def "a status read while the job's refresh is in flight reports UNKNOWN instead of failing to cast LOADING"() {
        given: "a refresh's LOADING placeholder is the cached entry (initJobStatus stores the export-side SynchState.LOADING," +
                " which ImportSynchState has no equivalent of)"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        def job = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getVersion() >> 1L
            getScmImportMetadata() >> [commitId: commit.name]
        }
        plugin.initJobsStatus([job])
        assert plugin.jobStateMap['123'].synch == SynchState.LOADING

        when:
        def status = plugin.getJobStatus(job, null)

        then:
        noExceptionThrown()
        status.synchState == ImportSynchState.UNKNOWN
        status.actions.isEmpty()
    }

    def "a DELETE that lands during a refresh's initial commit lookup is not undone by that refresh"() {
        given: "the job is tracked, and its DELETE event fires while refreshJobStatus is still reading" +
                " the job's import metadata (before the refresh used to install its marker)"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        boolean deleted = false
        JobScmReference job = null
        job = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getVersion() >> 1L
            getScmImportMetadata() >> {
                if (!deleted) {
                    deleted = true
                    plugin.jobChanged(Stub(JobChangeEvent) {
                        getOriginalJobReference() >> job
                        getJobReference() >> job
                        getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
                    }, job)
                }
                [commitId: commit.name]
            }
        }
        plugin.importTracker.trackJobAtPath(job, 'job1-123.xml')
        deleted = false

        when:
        plugin.getJobStatus(job, null)

        then: "the deleted job is neither re-tracked nor re-cached by the in-flight refresh"
        deleted
        plugin.importTracker.trackedPath('123') == null
        plugin.jobStateMap['123'] == null
    }

    def "a status request that began before a DELETE does not re-track or re-cache the job once the DELETE has finished"() {
        given: "a status request paused in its outer path lookup, before the refresh installs its marker"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        JobScmReference job = null
        job = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> {
                if (Thread.currentThread().name == 'stale-status') {
                    resolving.countDown()
                    proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                'job1'
            }
            getGroupPath() >> ''
            getVersion() >> 1L
            getScmImportMetadata() >> [commitId: commit.name]
        }
        plugin.importTracker.trackJobAtPath(job, 'job1-123.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def requester = new Thread({
            try { plugin.getJobStatus(job, null) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-status')
        requester.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted completely, then the stale request resumes"
        plugin.jobChanged(Stub(JobChangeEvent) {
            getOriginalJobReference() >> job
            getJobReference() >> job
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }, job)
        proceed.countDown()
        requester.join(30000)

        then:
        !requester.alive
        failures.get() == null
        plugin.importTracker.trackedPath('123') == null
        plugin.jobStateMap['123'] == null
        plugin.deletionRecordCount() == 0
    }

    def "a rename handler that began before a DELETE does not re-add the deleted job's mappings"() {
        given: "a MODIFY_RENAME handler paused in its first path lookup"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def oldRef = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
        }
        def newRef = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> {
                if (Thread.currentThread().name == 'stale-rename') {
                    resolving.countDown()
                    proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                'job1renamed'
            }
            getGroupPath() >> ''
        }
        plugin.importTracker.trackJobAtPath(oldRef, 'job1-123.xml')
        JobChangeEvent renameEvent = Stub(JobChangeEvent) {
            getOriginalJobReference() >> oldRef
            getJobReference() >> newRef
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def renamer = new Thread({
            try {
                plugin.jobChanged(renameEvent, newRef)
            } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-rename')
        renamer.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted completely, then the stale rename resumes"
        plugin.jobChanged(Stub(JobChangeEvent) {
            getOriginalJobReference() >> oldRef
            getJobReference() >> newRef
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }, oldRef)
        proceed.countDown()
        renamer.join(30000)

        then:
        !renamer.alive
        failures.get() == null
        plugin.importTracker.trackedPath('123') == null
        !plugin.importTracker.wasRenamed('job1-123.xml')
    }

    def "a recreated job's tracking is not erased by the older DELETE's untracking"() {
        given: "a DELETE paused inside untrackJob, after it recorded the deletion"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        def inUntrack = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        plugin.importTracker = new ImportTracker() {
            @Override
            String untrackJob(String jobId) {
                if (Thread.currentThread().name == 'deleter') {
                    inUntrack.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                return super.untrackJob(jobId)
            }
        }
        def ref = Stub(JobScmReference) {
            getId() >> '123'; getJobName() >> 'job1'; getGroupPath() >> ''
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def deleter = new Thread({
            try {
                plugin.jobChanged(Stub(JobChangeEvent) {
                    getOriginalJobReference() >> ref
                    getJobReference() >> ref
                    getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
                }, ref)
            } catch (Throwable x) { failures.compareAndSet(null, x) }
        }, 'deleter')
        deleter.start()
        assert inUntrack.await(30, java.util.concurrent.TimeUnit.SECONDS)

        and: "the recreated job's refresh tracks its path under the status-map lock, as ifCurrentRefresh does"
        def recreated = new Thread({
            try {
                plugin.asWriter { synchronized (plugin.jobStateMap) { plugin.importTracker.trackJobAtPath(ref, 'job1-123.xml') } }
            } catch (Throwable x) { failures.compareAndSet(null, x) }
        }, 'recreated')
        recreated.start()
        recreated.join(1500)

        when: "the DELETE finishes its untracking"
        release.countDown()
        deleter.join(30000)
        recreated.join(30000)

        then: "the recreated job stays tracked"
        !deleter.alive
        !recreated.alive
        failures.get() == null
        plugin.importTracker.trackedPath('123') == 'job1-123.xml'
    }

    def "a MODIFY_RENAME event invalidates the job's in-flight status refresh marker"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) { getFrameworkProject() >> 'GitImportPluginSpec' })
        def oldRef = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getScmImportMetadata() >> [commitId: commit.name]
        }
        def newRef = Stub(JobScmReference) {
            getId() >> '123'
            getJobName() >> 'job1renamed'
            getGroupPath() >> ''
            getScmImportMetadata() >> [commitId: commit.name]
        }
        plugin.importTracker.trackJobAtPath(oldRef, 'job1-123.xml')
        def marker = [synch: ImportSynchState.UNKNOWN]
        plugin.jobStateMap['123'] = marker
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> oldRef
            getJobReference() >> newRef
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }

        when:
        plugin.jobChanged(event, newRef)

        then: "a still-running older refresh can no longer pass its current-marker check and re-track the old path"
        plugin.jobStateMap['123'] == null
        plugin.importTracker.wasRenamed('job1-123.xml')
    }

    def "ImportJobs resolves the renamed job's UUID through the target path, not the stale original path"() {
        given: "a rename A->B already detected by a prior status refresh - jobRenamed's" +
                " untrackJobPaths already cleared the job's forward mapping at A (the original" +
                " path), leaving only B mapped to the job and the A->B rename record in" +
                " renamedTrackedItems"
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        GitExportPluginSpec.renameCommitFile(origindir, git, 'job1-123.xml', 'job1-rename-123.xml', 'blah 333')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })

        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        //a prior status refresh detects the rename and records it in the tracker
        plugin.getJobStatus(job, null)
        assert plugin.importTracker.trackedJob('job1-123.xml') == null
        assert plugin.importTracker.trackedJob('job1-rename-123.xml') == '123'

        def importer = Mock(JobImporter)
        com.dtolabs.rundeck.plugins.scm.JobRenamed capturedRenamedJob = null

        when: "the user imports the renamed path"
        new org.rundeck.plugin.scm.git.imp.actions.ImportJobs('import-jobs', 'Import', 'Import', null)
                .performAction(
                        Mock(ScmOperationContext) { getFrameworkProject() >> projectName },
                        plugin,
                        importer,
                        ['job1-rename-123.xml'],
                        [:]
                )

        then: "the importer is told the existing job's real UUID, not null"
        1 * importer.importFromStream(_, _, _, _, _) >> { args ->
            capturedRenamedJob = args[4]
            Mock(ImportResult) {
                isSuccessful() >> true
                getJob() >> null
            }
        }
        capturedRenamedJob != null
        capturedRenamedJob.uuid == '123'
    }

    def "get status fetch fails throws ScmPluginException"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir, [fetchAutomatically: 'true'])

        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> 'test'
        })

        // Delete origin to make fetch fail
        FileUtils.delete(origindir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)

        when:
        plugin.getStatus(Mock(ScmOperationContext))

        then:
        // A fetch failure signals the remote is unreachable — throw so the caller can surface a
        // clear "Git server unavailable" message instead of a misleading local-state status.
        ScmPluginException e = thrown()
        e.message.contains('Fetch from the repository failed')
    }

    def "get status succeeds with a configured fetch timeout"() {
        // A custom fetchTimeout must be plumbed through to the JGit fetch command
        // (BaseGitPlugin#fetchFromRemote, RUN-4525) without breaking a normal,
        // fast local fetch against a reachable remote.
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir, [fetchAutomatically: 'true', fetchTimeout: '5'])

        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> 'test'
        })

        when:
        def status = plugin.getStatus(Mock(ScmOperationContext))

        then:
        status != null
    }

    def "scmImport untracks the path of a successfully deleted job so DELETE_NEEDED clears"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')

        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()

        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(context)

        def job = Stub(JobScmReference) {
            getId() >> '123'
            getScmImportMetadata() >> ["commitId": commit.name]
        }
        //simulate the job having been previously imported/tracked at this path, plus a second
        //forward mapping left behind by a rename re-assertion
        plugin.importTracker.trackJobAtPath(job, 'job1-123.xml')
        plugin.importTracker.jobRenamed(job, 'job1-123.xml', 'renamed/job1-123.xml')
        plugin.importTracker.trackJobAtPath(job, 'job1-123.xml')

        JobImporter importer = Mock(JobImporter)

        when:
        plugin.scmImport(context, GitImportPlugin.ACTION_IMPORT_JOBS, importer, [], ['123'], [:])

        then:
        1 * importer.deleteJob(projectName, '123') >> Mock(ImportResult) {
            isSuccessful() >> true
        }

        then:
        //no tracked path for this deleted job can remain, or getStatusInternal will keep reporting
        //DELETE_NEEDED even though the job is already gone
        plugin.importTracker.trackedPath('123') == null
        !plugin.importTracker.trackedPaths().contains('job1-123.xml')
        !plugin.importTracker.trackedPaths().contains('renamed/job1-123.xml')
    }

    /**
     * Test map that simulates a loader removing an entry between two live-map reads.
     */
    private static class DisappearingEntryMap<K, V> extends LinkedHashMap<K, V> {
        private int readCount

        @Override
        V get(Object key) {
            readCount++
            if (readCount > 1) {
                remove(key)
                return null
            }
            super.get(key)
        }
    }

    /**
     * Test map that rejects iteration unless its monitor is held, matching the contract of
     * {@link Collections#synchronizedMap(Map)}.
     */
    private static class MonitorCheckedMap<K, V> extends LinkedHashMap<K, V> {
        @Override
        boolean containsKey(Object key) {
            if (!Thread.holdsLock(this)) {
                throw new ConcurrentModificationException('containsKey requires the map monitor')
            }
            super.containsKey(key)
        }

        @Override
        V put(K key, V value) {
            if (!Thread.holdsLock(this)) {
                throw new ConcurrentModificationException('put requires the map monitor')
            }
            super.put(key, value)
        }

        @Override
        Set<Map.Entry<K, V>> entrySet() {
            if (!Thread.holdsLock(this)) {
                throw new ConcurrentModificationException('Iteration requires the map monitor')
            }
            super.entrySet()
        }
    }

    def "init job status synchronizes the check and insert on the job-state map"() {
        given:
        def plugin = new GitImportPlugin(Mock(Import), [])
        plugin.jobStateMap = new MonitorCheckedMap<String, Map>()
        def jobs = [
                Stub(JobScmReference) {
                    getId() >> '123'
                    getVersion() >> 1
                }
        ]

        when:
        plugin.initJobsStatus(jobs)

        then:
        plugin.jobStateMap['123'].synch == SynchState.LOADING
    }

    def "lastCommitForPath reuses the path index while HEAD is unchanged and rebuilds after a commit"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        GitExportPluginSpec.addCommitFile(origindir, git, 'job2-456.xml', 'blah2')

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })
        def job = Mock(JobScmReference) {
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
            getProject() >> projectName
            getId() >> '123'
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getImportVersion() >> 12L
            getVersion() >> 12L
        }

        when:
        def status1 = plugin.getJobStatus(job, null)
        def memo1 = plugin.lastCommitMemo
        def status2 = plugin.getJobStatus(job, null)
        def memo2 = plugin.lastCommitMemo

        then:
        status1.synchState == ImportSynchState.CLEAN
        status2.synchState == ImportSynchState.CLEAN
        memo1.is(memo2)
        memo1.commits.keySet() == ['job1-123.xml', 'job2-456.xml'] as Set

        when: "the job file changes upstream and the local clone pulls it"
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'changed')
        plugin.git.pull().call()
        def status3 = plugin.getJobStatus(job, null)

        then:
        !memo1.is(plugin.lastCommitMemo)
        status3.synchState == ImportSynchState.IMPORT_NEEDED

        cleanup:
        git.close()
    }

    def "lastCommitForPath resolves a merge that keeps one side to the same commit as the exact log"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def repo = git.repository
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'v1')
        git.branchCreate().setName('dev').call()
        // master changes first, dev later; the merge keeps master's version
        def masterCommit = GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'v3')
        git.checkout().setName('dev').call()
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'v2')
        git.checkout().setName('master').call()
        git.merge().include(repo.resolve('dev')).setStrategy(MergeStrategy.OURS).call()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })

        when:
        def result = plugin.lastCommitForPath('job1-123.xml')
        def head = GitUtil.getHead(plugin.repo)

        then:
        result == GitUtil.lastCommitForPath(plugin.repo, plugin.git, 'job1-123.xml')
        result.name == masterCommit.name
        plugin.lastCommitMemo.head == head

        cleanup:
        git.close()
    }

    def "cluster fix continues when the automatic pull fails"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def failure = new ScmPluginException(
                'Could not access the Git repository. See the server log for details.',
                new TransportException('https', new IOException('config'))
        )
        def plugin = new GitImportPlugin(config, []) {
            @Override
            PullResult gitPull(ScmOperationContext operationContext, Git git1 = null) {
                throw failure
            }
        }
        plugin.initialize(context)

        git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah2')
        git.push()
        git.close()

        when:
        def status = plugin.clusterFixJobs(context, [])

        then:
        status == [:]
    }

    def "cluster fix still fails when the automatic pull fails for another reason"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        ScmOperationContext context = Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        }
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def failure = new ScmPluginException('other', new IllegalStateException('nope'))
        def plugin = new GitImportPlugin(config, []) {
            @Override
            PullResult gitPull(ScmOperationContext operationContext, Git git1 = null) {
                throw failure
            }
        }
        plugin.initialize(context)

        git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah2')
        git.push()
        git.close()

        when:
        plugin.clusterFixJobs(context, [])

        then:
        def thrown = thrown(ScmPluginException)
        thrown.is(failure)
    }

    def "a job whose refresh fails does not leave the remaining jobs of the batch stuck loading"() {
        given:
        def projectName = 'GitImportPluginSpec'
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)

        Git git = GitExportPluginSpec.createGit(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, git, 'job2-456.xml', 'blah')
        git.close()

        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> projectName
        })
        def failure = new IllegalStateException('refresh failed')
        def bad = Stub(JobScmReference) {
            getId() >> '123'
            getVersion() >> 1L
            getJobName() >> 'job1'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job1'
            getScmImportMetadata() >> { throw failure }
        }
        def good = Stub(JobScmReference) {
            getId() >> '456'
            getVersion() >> 12L
            getImportVersion() >> 12L
            getJobName() >> 'job2'
            getGroupPath() >> ''
            getJobAndGroup() >> 'job2'
            getProject() >> projectName
            getScmImportMetadata() >> [commitId: commit.name, url: origindir.absolutePath]
        }
        def jobs = [bad, good]
        plugin.initJobsStatus(jobs)

        when:
        plugin.refreshJobsStatus(jobs)

        then: "the first failure is still reported to the caller"
        def thrown = thrown(IllegalStateException)
        thrown.is(failure)

        and: "the later job was refreshed instead of left on its loading placeholder"
        plugin.jobStateMap['456'].synch == ImportSynchState.CLEAN

        and: "the failed job's placeholder is gone, so a later request retries"
        plugin.jobStateMap['123'] == null

        and: "the bulk-load flag is released"
        !plugin.bulkStatusLoading
    }

    def "cleanup closes the current repository"() {
        given:
        def plugin = new GitImportPlugin(createTestConfig(new File(tempdir, 'scm'), new File(tempdir, 'origin')), [])
        def repo = Mock(BaseGitPluginSpec.RepositoryMock)
        plugin.git = new Git(repo)

        when:
        plugin.cleanup()

        then:
        1 * repo.close()
    }

    def "totalClean closes the repository and removes the working directory"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Import config = createTestConfig(gitdir, origindir)
        Git git = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'job1-123.xml', 'blah')
        git.close()
        def plugin = new GitImportPlugin(config, [])
        plugin.initialize(Mock(ScmOperationContext) {
            getFrameworkProject() >> 'GitImportPluginSpec'
        })
        def repo = Spy(plugin.git.repository)
        plugin.git = new Git(repo)

        when:
        plugin.totalClean()

        then:
        1 * repo.close()
        !gitdir.exists()
    }
}
