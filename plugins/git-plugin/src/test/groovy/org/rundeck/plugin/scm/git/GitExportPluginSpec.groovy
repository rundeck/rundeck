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

import com.dtolabs.rundeck.core.jobs.JobReference
import com.dtolabs.rundeck.core.storage.StorageTreeImpl
import com.dtolabs.rundeck.plugins.scm.JobChangeEvent
import com.dtolabs.rundeck.plugins.scm.JobExportReference
import com.dtolabs.rundeck.plugins.scm.JobFileMapper
import com.dtolabs.rundeck.core.jobs.JobRevReference
import com.dtolabs.rundeck.plugins.scm.JobScmReference
import com.dtolabs.rundeck.plugins.scm.JobSerializer
import com.dtolabs.rundeck.plugins.scm.ScmOperationContext
import com.dtolabs.rundeck.plugins.scm.ScmPluginException
import com.dtolabs.rundeck.plugins.scm.ScmPluginInvalidInput
import com.dtolabs.rundeck.plugins.scm.ScmUserInfo
import com.dtolabs.rundeck.plugins.scm.ScmUserInfoMissing
import com.dtolabs.rundeck.plugins.scm.SynchState
import org.eclipse.jgit.api.CommitCommand
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.util.FileUtils
import org.eclipse.jgit.util.SystemReader
import org.rundeck.plugin.scm.git.config.Common
import org.rundeck.plugin.scm.git.config.Config
import org.rundeck.plugin.scm.git.config.Export
import org.rundeck.plugin.scm.git.exp.actions.CommitJobsAction
import org.rundeck.plugin.scm.git.exp.actions.TagAction
import spock.lang.Specification
import spock.lang.Unroll

import java.util.concurrent.atomic.AtomicLong

/**
 * Created by greg on 8/31/15.
 */
class GitExportPluginSpec extends Specification {

    File tempdir

    def setup() {
        tempdir = File.createTempFile("GitExportPluginSpec", "-test")
        tempdir.delete()
        SystemReader.setInstance(new TestSystemReader())
    }

    def cleanup() {
        if (tempdir.exists()) {
            FileUtils.delete(tempdir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)
        }
    }

    /**
     * Test map that requires callers to hold the map monitor for compound access.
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
    }

    @Unroll
    def "create plugin, required input"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        Map<String, String> input = [
                dir                  : gitdir.absolutePath,
                pathTemplate         : '${job.group}${job.name}-${job.id}.xml',
                branch               : 'master',
                committerName        : 'test user',
                committerEmail       : 'test@example.com',
                strictHostKeyChecking: 'yes',
                format               : 'xml',
                // Groovy 5 gave File an asBoolean() based on existence, so a File pointing at a
                // path that does not exist is now falsy. Config.configure() tests required inputs
                // with `if (!input[prop.name])`, so this entry -- a File in a Map<String,String>,
                // for a directory this feature never creates -- started reading as missing and
                // made every iteration fail on "url cannot be null". Pass the String the map type
                // already declares, as the sibling `dir` entry does.
                url                  : new File(tempdir, 'origin').absolutePath,
        ]
        input.remove(requiredInputName)

        when:
        def config = Config.create(Export, input)

        then:
        ScmPluginInvalidInput e = thrown()
        e.message == requiredInputName + ' cannot be null'
        e.report.errors[requiredInputName] == 'cannot be null'



        where:
        _ | requiredInputName
        _ | 'dir'
        _ | 'pathTemplate'
        _ | 'branch'
        _ | 'committerName'
        _ | 'committerEmail'
        _ | 'url'
        _ | 'strictHostKeyChecking'
        _ | 'format'

    }

    def "create plugin, ok"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        git.close()

        def context = Mock(ScmOperationContext)
        when:
        def plugin = new GitExportPlugin(config)
        plugin.initialize(context)

        then:
        gitdir.isDirectory()
        new File(gitdir, '.git').isDirectory()
        openGit(gitdir).repository.getFullBranch()=='refs/heads/master'

    }

    def "create plugin, using config.format in the path template"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(
                gitdir,
                origindir,
                [
                        pathTemplate: 'blah.${config.format}',
                        format      : format
                ]
        )
        //create a git dir
        createGit(origindir).close()

        //create plugin
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        def path = plugin.mapper.fileForJob(Mock(JobReference))

        then:
        path == new File(gitdir, 'blah.' + format)

        where:
        format | _
        'xml'  | _
        'yaml' | _
    }

    def "create plugin, using sourceId in the path template"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(
                gitdir,
                origindir,
                [
                        pathTemplate      : '${job.sourceId}.x',
                        format            : 'xml',
                        exportUuidBehavior: 'original'
                ]
        )
        //create a git dir
        createGit(origindir).close()

        //create plugin
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        def path = plugin.mapper.fileForJob(Mock(JobScmReference) {
            getSourceId() >> sourceId
            getId() >> jobid
        }
        )

        then:
        path == new File(gitdir, '123.x')

        where:
        sourceId | jobid | _
        '123'    | '234' | _
        null     | '123' | _
    }


    def "re initialize plugin with new url"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        def origin2dir = new File(tempdir, 'origin2')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create origin2
        Export config2 = createTestConfig(gitdir, origin2dir)
        def git2 = createGit(origin2dir)
        def commit2 = addCommitFile(origin2dir, git2, 'testcommit.txt', 'blee')
        git2.close()

        def plugin = new GitExportPlugin(config2)

        when:
        plugin.initialize(context)

        then:
        gitdir.isDirectory()
        new File(gitdir, '.git').isDirectory()
        //loose file has been removed
        !testfile.exists()
        new File(gitdir,'testcommit.txt').exists()
        new File(gitdir,'testcommit.txt').text=='blee'
    }

    def "re initialize plugin with new branch"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create dev branch
        def git2 = openGit(origindir)
        git2.branchCreate().setName('dev').call()
        git2.checkout().setName('dev').call()
        def commit2 = addCommitFile(origindir, git2, 'testcommit.txt', 'blee')
        git2.close()

        Export config2 = createTestConfig(gitdir, origindir,[
                branch:'dev'
        ])
        def plugin = new GitExportPlugin(config2)

        when:
        plugin.initialize(context)

        then:
        gitdir.isDirectory()
        new File(gitdir, '.git').isDirectory()
        //loose file has been removed
        !testfile.exists()
        new File(gitdir,'testcommit.txt').exists()
        new File(gitdir,'testcommit.txt').text=='blee'
        openGit(gitdir).repository.getFullBranch()=='refs/heads/dev'
    }
    def "re initialize plugin with same branch"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create dev branch
        def git2 = openGit(origindir)
        git2.branchCreate().setName('dev').call()
        git2.checkout().setName('dev').call()
        def commit2 = addCommitFile(origindir, git2, 'testcommit.txt', 'blee')
        git2.close()

        def plugin = new GitExportPlugin(config)

        when:
        plugin.initialize(context)

        then:
        gitdir.isDirectory()
        new File(gitdir, '.git').isDirectory()
        //loose file has been removed
        testfile.exists()
        new File(gitdir,'testcommit.txt').exists()
        new File(gitdir,'testcommit.txt').text=='blah'
        openGit(gitdir).repository.getFullBranch()=='refs/heads/master'
    }

    def "get input view for commit action"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def context = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(context)
        def path = 'testfile'
        def localfile = new File(gitdir, path)
        localfile << 'blah'

        when:
        def view = plugin.getInputViewForAction(context, GitExportPlugin.JOB_COMMIT_ACTION_ID)

        then:
        view.title == "Commit Changes to Git"
        view.actionId == GitExportPlugin.JOB_COMMIT_ACTION_ID
        view.properties.size() == 3
        view.properties*.name == [
                CommitJobsAction.P_MESSAGE,
                TagAction.P_TAG_NAME,
                CommitJobsAction.P_PUSH
        ]

    }

    def "job commit during the bulk-init LOADING window fails with an actionable message instead of NPE"() {
        given: "item 32's bulkStatusLoading flag is set (the brief bulk-init window), so" +
                " getStatusInternal returns LOADING with gitStatus == null"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobExportReference)
        plugin.initJobsStatus([jobref])

        when:
        plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, [message: 'test'])

        then:
        ScmPluginException e = thrown()
        e.message == "Git status is still loading, please try again shortly"
    }

    def "get input view for push action during the bulk-init LOADING window does not NPE"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobExportReference)
        plugin.initJobsStatus([jobref])

        when:
        def view = plugin.getInputViewForAction(ctxt, GitExportPlugin.PROJECT_PUSH_ACTION_ID)

        then:
        noExceptionThrown()
        view.properties.find { it.name == 'status' }.defaultValue.contains('still loading')
    }

    def "get input view for synch action during the bulk-init LOADING window does not NPE"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobExportReference)
        plugin.initJobsStatus([jobref])

        when:
        def view = plugin.getInputViewForAction(ctxt, GitExportPlugin.PROJECT_SYNCH_ACTION_ID)

        then:
        noExceptionThrown()
        view.properties.find { it.name == 'status' }.defaultValue.contains('still loading')
    }

    def "synch action perform during the bulk-init LOADING window fails with an actionable message instead of NPE"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobExportReference)
        plugin.initJobsStatus([jobref])

        when:
        plugin.export(ctxt, GitExportPlugin.PROJECT_SYNCH_ACTION_ID, [jobref] as Set, [] as Set, [:])

        then:
        ScmPluginException e = thrown()
        e.message == "Git status is still loading, please try again shortly"
    }

    static Export createTestConfig(File gitdir, File origindir, Map<String, String> override = [:]) {
        Map<String, String> input = [
                dir                  : gitdir.absolutePath,
                pathTemplate         : '${job.group}${job.name}-${job.id}.xml',
                branch               : 'master',
                committerName        : 'test user',
                committerEmail       : 'test@example.com',
                format               : 'xml',
                strictHostKeyChecking: 'yes',
                url                  : origindir.absolutePath
        ] + override
        def config = Config.create(Export, input)
        config
    }

    def "get job status, does not exist in repo"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: stripUuid ? 'remove' : 'preserve'])

        //create a git dir
        def git = createGit(origindir)

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        when:
        def status = plugin.getJobStatus(jobref)

        then:
        status != null
        status.synchState == SynchState.CREATE_NEEDED
        status.commit == null
        1 * serializer.serialize('xml', _, (!stripUuid), null) >> { args ->
            args[1].write('data'.bytes)
        }
        0 * serializer.serialize(*_)

        where:
        stripUuid | _
        true      | _
        false     | _
    }

    def "get job status, exists in repo"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'a/b/name-xyz.xml', 'blah')

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        when:
        def status = plugin.getJobStatus(jobref)

        then:
        status != null
        status.synchState == state
        status.commit != null
        status.commit.asMap().authorTimeZone != null
        status.commit.asMap().date != null
        status.commit.asMap().authorTime != null

        status.commit.asMap().message == 'test commit'
        status.commit.asMap().authorEmail == 'test@example.com'
        status.commit.asMap().authorName == 'test user1'
        status.commit.asMap().commitId == commit.name
        status.commit.asMap().commitId6 == commit.abbreviate(6).name()
        1 * serializer.serialize('xml', _, _,_) >> {
            it[1].write(contents.bytes)
        }
        0 * serializer.serialize(*_)

        where:
        contents | state
        'bloo'   | SynchState.EXPORT_NEEDED
        'blah'   | SynchState.CLEAN
    }

    def "get file diff, new content"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        if (orig) {
            def commit = addCommitFile(origindir, git, 'a/b/name-xyz.xml', orig)
        }

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobExportReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        when:
        def diff = plugin.getFileDiff(jobref)

        then:
        diff != null
        diff.modified == modified
        diff.newNotFound == newNotFound
        diff.oldNotFound == oldNotFound
        diff.content == (modified ? """@@ -1 +1 @@
-${orig}+${contents}""" : orig ? '' : null)

        1 * serializer.serialize('xml', _, _,_) >> {
            it[1].write(contents.bytes)
        }
        0 * serializer.serialize(*_)

        where:
        orig     | contents | modified | newNotFound | oldNotFound
        'blah\n' | 'bloo\n' | true     | false       | false
        'blah\n' | 'blah\n' | false    | false       | false
        null     | 'blah\n' | false    | false       | true

    }

    def "get status clean"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        def status = plugin.getStatus(Mock(ScmOperationContext))

        then:
        status!=null
        status.state==SynchState.CLEAN
        status.message==null

    }

    def "get status clean with a configured fetch timeout"() {
        // A custom fetchTimeout must be plumbed through to the JGit fetch/pull commands
        // (BaseGitPlugin#fetchFromRemote/gitPull, RUN-4525) without breaking a normal,
        // fast local fetch against a reachable remote.
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [fetchTimeout: '5'])

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        def status = plugin.getStatus(Mock(ScmOperationContext))

        then:
        status!=null
        status.state==SynchState.CLEAN
        status.message==null
    }
    def "get status fetch fails throws ScmPluginException"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        //delete origin contents, will cause fetch to fail
        FileUtils.delete(origindir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)

        when:
        plugin.getStatus(Mock(ScmOperationContext))

        then:
        // A fetch failure signals the remote is unreachable — throw so the caller can surface a
        // clear "Git server unavailable" message instead of a misleading local-state status.
        ScmPluginException e = thrown()
        e.message == 'Fetch from the repository failed: Could not access the Git repository. See the server log for details.'
    }

    static RevCommit addCommitFile(final File gitdir, final Git git, final String path, final String content) {
        def outfile = new File(gitdir, path)
        outfile.parentFile.mkdirs()
        outfile.withOutputStream {
            it.write(content.bytes)
        }
        git.add().addFilepattern(path).call()

        CommitCommand commit1 = git.commit().setMessage('test commit').setCommitter(new PersonIdent(
                'test user1',
                'test@example.com'
        )
        )
        commit1.setOnly(path)
        commit1.call()
    }

    static RevCommit renameCommitFile(final File gitdir, final Git git, final String oldPath, final String newPath, final String content) {
        def outfile = new File(gitdir, oldPath)
        def newfile = new File(gitdir, newPath)
        outfile.renameTo(newfile)
        newfile.withOutputStream {
            it.write(content.bytes)
        }
        outfile.delete()
        git.add().addFilepattern(oldPath).call()
        git.add().addFilepattern(newPath).call()

        CommitCommand commit1 = git.commit().setMessage('rename commit').setCommitter(new PersonIdent(
                'test user1',
                'test@example.com'
        )
        )
        commit1.setOnly(oldPath)
        commit1.setOnly(newPath)
        commit1.call()
    }

    def "get local file and path for job"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [pathTemplate: template])

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))


        def jobref = Stub(JobRevReference) {
            getJobName() >> 'name'
            getGroupPath() >> groupPath
            getId() >> 'xyz'
        }
        when:
        def result = plugin.getLocalFileForJob(jobref)
        def relative = plugin.getRelativePathForJob(jobref)

        then:
        result == new File(gitdir, path)
        relative == path


        where:
        groupPath | path               | template
        'a/b'     | 'a/b/name-xyz.xml' | '${job.group}${job.name}-${job.id}.xml'
        'a'       | 'a/name-xyz.xml'   | '${job.group}${job.name}-${job.id}.xml'
        ''        | 'name-xyz.xml'     | '${job.group}${job.name}-${job.id}.xml'
        null      | 'name-xyz.xml'     | '${job.group}${job.name}-${job.id}.xml'

        'a/b'     | 'job-xyz.xml'      | 'job-${job.id}.xml'
        'a'       | 'job-xyz.xml'      | 'job-${job.id}.xml'
        ''        | 'job-xyz.xml'      | 'job-${job.id}.xml'
        null      | 'job-xyz.xml'      | 'job-${job.id}.xml'
    }

    def "get local file and path for job with sourceId"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [pathTemplate: template])

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))


        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> groupPath
            getId() >> 'abc'
            getSourceId() >> 'xyz'
        }
        when:
        def result = plugin.getLocalFileForJob(jobref)
        def relative = plugin.getRelativePathForJob(jobref)

        then:
        result == new File(gitdir, path)
        relative == path


        where:
        groupPath | path               | template
        'a/b'     | 'a/b/name-xyz.xml' | '${job.group}${job.name}-${job.sourceId}.xml'
        'a'       | 'a/name-xyz.xml'   | '${job.group}${job.name}-${job.sourceId}.xml'
        ''        | 'name-xyz.xml'     | '${job.group}${job.name}-${job.sourceId}.xml'
        null      | 'name-xyz.xml'     | '${job.group}${job.name}-${job.sourceId}.xml'

        'a/b'     | 'job-xyz.xml'      | 'job-${job.sourceId}.xml'
        'a'       | 'job-xyz.xml'      | 'job-${job.sourceId}.xml'
        ''        | 'job-xyz.xml'      | 'job-${job.sourceId}.xml'
        null      | 'job-xyz.xml'      | 'job-${job.sourceId}.xml'
    }

    static Git createGit(final File file) {
        Git.init().setDirectory(file).call()
    }
    static Git openGit(final File base) {
       def arepo = new FileRepositoryBuilder().setGitDir(new File(base, ".git")).setWorkTree(base).build()
       new Git(arepo)
    }


    @Unroll
    def "scm state for status"(Map data, String scmStatus) {
        given:

        def ltemp = File.createTempFile("GitExportPluginSpec", "-test")
        ltemp.delete()
        def gitdir = new File(ltemp, 'scm')
        def origindir = new File(ltemp, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def ctxt = Mock(ScmOperationContext)
        //create a git dir
        createGit(origindir)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def git = Git.open(gitdir)
        def path = 'testfile'
        def localfile = new File(gitdir, path)

        def revCommit = null

        if (data.mkcommit) {
            //commit the file
            localfile.createNewFile()
            localfile << 'testout'
            git.add().addFilepattern(path).call()
            //println(plugin.debugStatus(git.status().call()))
            revCommit = git.commit().setOnly(path).setMessage('test1').setCommitter('test', 'test@example.com').call()
        }


        if (data.create) {
            localfile << 'newdata'
        } else if (data.remove) {
            localfile.delete()
        } else if (data.untrack) {
            //commit the removal from the index without touching the file on disk: status.removed
            //only covers a *pending* (uncommitted) removal, so the removal must itself be
            //committed for git status to report the still-present file as untracked rather than
            //removed - matching the committed-but-untracked case the UNTRACKED branch covers
            git.rm().setCached(true).addFilepattern(path).call()
            revCommit = git.commit().setMessage('untrack').setCommitter('test', 'test@example.com').call()
        }
        def status = git.status().addPath(path).call()

        git.close()


        when:
        def result = plugin.scmStateForStatus(status, revCommit, path)
        if (ltemp.exists()) {
            FileUtils.delete(ltemp, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)
        }

        then:
        result == scmStatus


        where:
        data                            | scmStatus
        [:]                             | 'NOT_FOUND'
        [create: true]                  | 'NEW'
        [mkcommit: true, create: true]  | 'MODIFIED'
        [mkcommit: true, remove: true]  | 'DELETED'
        [mkcommit: true, untrack: true] | 'UNTRACKED'
    }


    def "job commit with no changes"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobExportReference)

        def input = [:]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, [] as Set, input)

        then:
        ScmPluginException e = thrown()
        e.message == 'No changes to local git repo need to be exported'

    }

    def "job commit with missing commit message"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah')
        localfile << 'blah'

        def jobref = Stub(JobExportReference)
        def input = [:]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, input)

        then:
        ScmPluginException e = thrown()
        e.message == "A ${CommitJobsAction.P_MESSAGE} is required".toString()
    }

    def "commit job no local changes"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)


        def jobref = Stub(JobExportReference)
        def input = [:]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, input)

        then:
        ScmPluginException e = thrown()
        e.message == 'No changes to local git repo need to be exported'
    }

    def "commit missing jobs and paths"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah')
        localfile << 'blah'


        def input = [commitMessage: "test"]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, [] as Set, input)

        then:
        ScmPluginException e = thrown()
        e.message == 'No jobs were selected'
    }

    def "commit with deleted paths that do not exist in repo"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah', 'blah')
        def localfile = new File(gitdir, 'blah')
        localfile<<'newtext'


        def input = [message: "test"]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, ['dne'] as Set, input)

        then:
        result!=null
        result.success
        !result.id
        result.message=='No git changes needed'
    }

    def "an explicitly requested tag is still created even when there are no git changes to commit"() {
        given: "the same 'nothing to commit for this request' situation as above"

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah', 'blah')
        def localfile = new File(gitdir, 'blah')
        localfile << 'newtext'

        def input = [message: "test", tagName: "v-no-changes"]
        when: "a tag is explicitly requested alongside the commit action"
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, ['dne'] as Set, input)

        then: "the tag is created, not silently skipped because there was nothing new to commit"
        result != null
        result.success
        GitUtil.findTag('v-no-changes', plugin.git) != null
    }

    def "an explicitly requested tag and push both still happen when there are no git changes to commit"() {
        given: "the same 'nothing to commit for this request' situation as above, but with" +
                " push also requested - performTagAndPush's nothingCommittedAndNoPushRequested" +
                " check must not short-circuit before the push when push IS requested"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah', 'blah')
        def localfile = new File(gitdir, 'blah')
        localfile << 'newtext'

        def input = [message: "test", tagName: "v-no-changes-push", (CommitJobsAction.P_PUSH): 'true']
        when: "a tag and a push are both explicitly requested alongside the commit action"
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, ['dne'] as Set, input)

        then: "the tag was created locally, and the result reflects the push, not just the commit"
        GitUtil.findTag('v-no-changes-push', plugin.git) != null
        result != null
        result.success
        result.message.startsWith('Remote push result:')
    }

    def "an explicitly requested push happens even when there is nothing to commit and no tag is requested"() {
        given: "the pathcount==0 branch (CommitJobsAction.perform's 'No git changes needed' case)" +
                " used to return immediately without calling performTagAndPush at all, silently" +
                " skipping an explicitly requested push - this covers that branch with push alone," +
                " since the tag+push test above only exercises the push reached via the tag block"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah', 'blah')
        def localfile = new File(gitdir, 'blah')
        localfile << 'newtext'

        def input = [message: "test", (CommitJobsAction.P_PUSH): 'true']
        when: "no tag is requested, only a push, with nothing selected to commit or delete"
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [] as Set, ['dne'] as Set, input)

        then: "the push still happens - the result reflects it, not just 'No git changes needed'"
        result != null
        result.success
        result.message.startsWith('Remote push result:')
    }

    def "commit with invalid tag should fail at validation without committing"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')
        localfile<<'newtext'


        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobExportReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def input = [message: "test", tagName: tagName]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, input)

        then:
        ScmPluginInvalidInput e = thrown()
        e.report.errors['tagName'] == 'Tag name is not valid: ' + tagName
        0 * serializer.serialize(*_)

        where:
        tagName     | _
        'asdf asdf' | _
    }

    def "tag action with invalid tag should fail at validation"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')
//        localfile<<'newtext'

        def input = [message: "test", tagName: tagName]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.PROJECT_TAG_ACTION_ID, [] as Set, [] as Set, input)

        then:
        ScmPluginInvalidInput e = thrown()
        e.report.errors['tagName'] == 'Tag name is not valid: ' + tagName

        where:
        tagName     | _
        'asdf asdf' | _
    }
    def "push action with invalid tag should fail at validation"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')
//        localfile<<'newtext'

        def input = [message: "test", tagName: tagName]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.PROJECT_PUSH_ACTION_ID, [] as Set, [] as Set, input)

        then:
        ScmPluginInvalidInput e = thrown()
        e.report.errors['tagName'] == 'Tag name is not valid: ' + tagName

        where:
        tagName     | _
        'asdf asdf' | _
    }

    def "push action treats up-to-date remote updates as success"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def originGit = createGit(origindir)
        def initialCommit = addCommitFile(origindir, originGit, 'blah-xyz.xml', 'blah')
        originGit.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        when:
        def result = plugin.export(ctxt, GitExportPlugin.PROJECT_PUSH_ACTION_ID, [] as Set, [] as Set, [:])

        then:
        result.success
        result.id == initialCommit.name
        result.commit.commitId == initialCommit.name
        result.message == "Remote push result: OK. (Commit: ${initialCommit.name})"
    }
    def "commit missing user info"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [
                committerName : '${user.fullName}',
                committerEmail: '${user.email}',]
        )

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo) {
            getFullName() >> userName
            getEmail() >> userEmail
        }
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah')
        localfile << 'blah'

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobExportReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def input = [message: "Test"]
        when:
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, input)

        then:
        ScmUserInfoMissing e = thrown()
        e.fieldName == expectedMissing

        where:
        userName | userEmail | expectedMissing
        null     | null      | 'committerName'
        'bob'    | null      | 'committerEmail'
        null     | 'a@b'     | 'committerName'
    }

    def "cleanup closes the current repository"() {
        given: "cleanup() used to call git.close(), a no-op once closeRepo=false (true for every" +
                " repo reload except the very first clone) - it must close the Repository directly"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def plugin = new GitExportPlugin(config)
        def repo = Mock(BaseGitPluginSpec.RepositoryMock)
        plugin.git = new Git(repo)

        when:
        plugin.cleanup()

        then:
        1 * repo.close()
    }

    def "job change delete removes file"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        !localfile.exists()
        plugin.jobStateMap['xyz'] == null
        result != null
        result.synchState == SynchState.EXPORT_NEEDED
    }

    def "job change delete logs and continues, without throwing, when the file cannot be deleted"() {
        given: "the job's file is a non-empty directory, so File.delete() returns false"

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah-xyz.xml')
        localfile.mkdirs()
        new File(localfile, 'child').text = 'blocks deletion'

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }

        when: "the deletion fails"
        def result = plugin.jobChanged(event, jobref)

        then: "no exception propagates (it would abort sibling listeners/events - see" +
                " JobEventsService.jobChanged/multiJobChanged), and the file isn't reported clean"
        noExceptionThrown()
        localfile.exists()
        result != null
        result.synchState == SynchState.EXPORT_NEEDED
        //the job's Rundeck record is already gone, so nothing will ever look this id up again -
        //don't leave a permanent per-failure entry behind (a small but real leak)
        plugin.jobStateMap['xyz'] == null
    }

    def "job change delete with a failed file removal replaces a stale CLEAN cache entry"() {
        given: "the job's cache already says CLEAN (from before this failed delete attempt)," +
                " and the file is a non-empty directory so File.delete() returns false"

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah-xyz.xml')
        localfile.mkdirs()
        new File(localfile, 'child').text = 'blocks deletion'
        plugin.jobStateMap['xyz'] = [synch: SynchState.CLEAN]

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }

        when: "the deletion fails"
        def result = plugin.jobChanged(event, jobref)

        then: "the stale CLEAN entry is replaced, not left in place - and not left cached forever"
        noExceptionThrown()
        result.synchState == SynchState.EXPORT_NEEDED
        plugin.jobStateMap['xyz'] == null
    }

    def "job change delete with a failed file removal still releases the file's serialize-revision counter"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()

        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext) {})
        def localfile = new File(gitdir, 'blah-xyz.xml')
        localfile.mkdirs()
        new File(localfile, 'child').text = 'blocks deletion'
        plugin.fileSerializeRevisionCounter.put(localfile, new java.util.concurrent.atomic.AtomicLong(1))

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> Mock(JobSerializer)
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }

        when: "the deletion fails"
        plugin.jobChanged(event, jobref)

        then: "the job is gone either way, so its counter entry must not be left behind"
        !plugin.fileSerializeRevisionCounter.containsKey(localfile)
    }

    def "a DELETE that lands during a refresh's initial path lookup is not undone by that refresh"() {
        given: "the job's DELETE event fires while refreshJobStatus is still resolving the job's path" +
                " (before the refresh used to install its marker)"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext) {})
        boolean deleting = false
        boolean deleted = false
        JobScmReference job = null
        job = Stub(JobScmReference) {
            getJobName() >> {
                //only from inside refreshJobStatus: getJobStatus's own cache check reads the name first,
                //and a delete landing there is before the refresh, not during it
                if (deleting && !deleted && Thread.currentThread().stackTrace.any { it.methodName == 'refreshJobStatus' }) {
                    deleted = true
                    plugin.jobChanged(Stub(JobChangeEvent) {
                        getOriginalJobReference() >> job
                        getJobReference() >> job
                        getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
                    }, job)
                }
                'blah'
            }
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> Mock(JobSerializer) {
                _ * serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }
        deleting = true

        when:
        plugin.getJobStatus(job)

        then: "the deleted job's file is not recreated and its status is not republished"
        deleted
        !new File(gitdir, 'blah-xyz.xml').exists()
        plugin.jobStateMap['xyz'] == null
    }

    def "job change modify overwrites file"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, _,_) >> { args ->
                args[1].write('newcontent'.bytes)
                return 10
            }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> theEventType
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        localfile.exists()
        localfile.text == 'newcontent'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.EXPORT_NEEDED

        where:
        theEventType                             | _
        JobChangeEvent.JobChangeEventType.MODIFY | _
    }

    def "a single job's in-flight status refresh does not report project-wide LOADING"() {
        given: "only the one-time bulk initJobsStatus()/refreshJobsStatus() sequence should make" +
                " getStatusInternal report the whole project as LOADING. An ordinary single-job" +
                " refresh (a status poll, a commit's cleanJobStatusCache, a jobChanged) installs" +
                " its own per-job LOADING placeholder in jobStateMap too, but that must not be" +
                " mistaken for the project-wide condition: doing so made getStatus (and anything" +
                " built on it, e.g. actionsAvailableForContext, CommitJobsAction, PushAction)" +
                " report LOADING with no git status attached for the duration of any unrelated" +
                " job's refresh"

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        //another job's change is already sitting uncommitted in the working tree - unrelated to
        //the job being refreshed below, but it's what CommitJobsAction would be invoked to commit
        new File(gitdir, 'a/b/otherjob-uncommitted.xml').text = 'needs commit'

        GitExportSynchState statusDuringRefresh = null
        def actionsDuringRefresh = null
        boolean ownPlaceholderStillLoadingDuringRefresh = false
        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getSourceId() >> '123'
            getVersion() >> 1L
            //a stored commit id that doesn't match local HEAD forces doRefreshJobStatus into its
            //serialize() branch, which only runs while this job's LOADING placeholder is installed
            getScmImportMetadata() >> ["commitId": "mismatched-commit-id"]
            getJobSerializer() >> serializer
        }

        when:
        def result = plugin.refreshJobStatus(jobref, 'a/b/testjob-xyz.xml')

        then: "project status and actions stayed real (not LOADING/empty) while this job's refresh was in flight"
        1 * serializer.serialize('xml', !null, true, null) >> { args ->
            //captured mid-refresh, while this job's own jobStateMap entry is still a placeholder
            ownPlaceholderStillLoadingDuringRefresh = plugin.jobStateMap['xyz'].synch == SynchState.LOADING
            statusDuringRefresh = plugin.getStatusInternal(ctxt, false)
            actionsDuringRefresh = plugin.actionsAvailableForContext(Stub(ScmOperationContext) {
                getFrameworkProject() >> 'testproj'
            })
            args[1].write('data'.bytes)
        }
        ownPlaceholderStillLoadingDuringRefresh
        statusDuringRefresh != null
        statusDuringRefresh.state != SynchState.LOADING
        //a real gitStatus is attached - CommitJobsAction/PushAction read this without NPE
        statusDuringRefresh.gitStatus != null
        !statusDuringRefresh.gitStatus.isClean()
        //the other job's uncommitted change is still visible and actionable
        actionsDuringRefresh*.id == [GitExportPlugin.PROJECT_COMMIT_ACTION_ID]

        and: "the real result replaces the placeholder once the refresh completes"
        result != null
        result.synch == SynchState.EXPORT_NEEDED
        plugin.getStatusInternal(ctxt, false).state != SynchState.LOADING
    }

    def "project status is LOADING only during the one-time bulk initJobsStatus/refreshJobsStatus sequence"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getSourceId() >> '123'
            getVersion() >> 1L
            getScmImportMetadata() >> [:]
            getJobSerializer() >> Stub(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }

        //the same list instance ScmLoaderService passes to both calls - refreshJobsStatus tells
        //this apart from an unrelated call (e.g. ImportJobs) by reference, not just contents
        def joblist = [jobref]

        expect: "LOADING before the bulk sequence starts is simply the uninitialized default"
        !plugin.bulkStatusLoading

        when:
        plugin.initJobsStatus(joblist)

        then: "the whole project is LOADING once the bulk placeholders are installed"
        plugin.bulkStatusLoading
        plugin.getStatusInternal(ctxt, false).state == SynchState.LOADING

        when:
        plugin.refreshJobsStatus(joblist)

        then: "LOADING clears once the bulk refresh completes"
        !plugin.bulkStatusLoading
        plugin.getStatusInternal(ctxt, false).state != SynchState.LOADING
    }

    def "refreshJobsStatus for an unrelated job list (e.g. ImportJobs after an import) does not clear an in-progress bulk load"() {
        given: "the bulk sequence is mid-flight (initJobsStatus ran, its matching refreshJobsStatus" +
                " hasn't yet) when an unrelated refreshJobsStatus call comes in for a different," +
                " equal-content-but-different-instance job list"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getSourceId() >> '123'
            getVersion() >> 1L
            getScmImportMetadata() >> [:]
            getJobSerializer() >> Stub(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }

        when:
        plugin.initJobsStatus([jobref])
        //a different List instance with the same content, as an unrelated caller would build
        plugin.refreshJobsStatus(new ArrayList([jobref]))

        then: "the bulk load is still reported in progress - the unrelated call didn't end it"
        plugin.bulkStatusLoading
        plugin.getStatusInternal(ctxt, false).state == SynchState.LOADING
    }

    def "initJobsStatus does not leave the project stuck LOADING forever if it throws"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def failingJobref = Stub(JobScmReference) {
            getId() >> { throw new RuntimeException('boom') }
        }

        when:
        plugin.initJobsStatus([failingJobref])

        then:
        thrown(RuntimeException)
        !plugin.bulkStatusLoading
        plugin.getStatusInternal(ctxt, false).state != SynchState.LOADING
        plugin.bulkStatusLoadingJobs == null
    }

    def "bulkStatusLoadingJobs is released once the bulk load completes"() {
        given: "a completed bulk initJobsStatus/refreshJobsStatus sequence"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getSourceId() >> '123'
            getVersion() >> 1L
            getScmImportMetadata() >> [:]
            getJobSerializer() >> Stub(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }
        def joblist = [jobref]

        when:
        plugin.initJobsStatus(joblist)

        then: "the reference is still held while the bulk load is in progress"
        plugin.bulkStatusLoadingJobs != null

        when:
        plugin.refreshJobsStatus(joblist)

        then: "it's released once the matching refreshJobsStatus call completes, so the stale" +
                " job list (and the ScheduledExecution refs its LazySerializer holds) doesn't" +
                " outlive the bulk load that needed it"
        plugin.bulkStatusLoadingJobs == null
    }

    def "job change serializer fails does not overwrite file"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, _,_) >> { args ->
                throw new IllegalArgumentException('failure')
            }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> theEventType
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        localfile.exists()
        localfile.text == 'blah'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.CLEAN

        where:
        theEventType                             | _
        JobChangeEvent.JobChangeEventType.MODIFY | _
    }

    @Unroll
    def "job change create creates file #isStripUuid"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: isStripUuid ? 'remove' : 'preserve'])

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, (!isStripUuid),_) >> { args ->
                args[1].write('newcontent'.bytes)
                return 10
            }
            0 * serialize(*_)

        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> theEventType
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        localfile.exists()
        localfile.text == 'newcontent'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.CREATE_NEEDED

        where:
        theEventType                             | isStripUuid
        JobChangeEvent.JobChangeEventType.CREATE | true
        JobChangeEvent.JobChangeEventType.CREATE | false
    }

    @Unroll
    def "job change create creates file with sourceId"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'original'])

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, false, expectId) >> { args ->
                args[1].write('newcontent'.bytes)
                return 10
            }
            0 * serialize(*_)

        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
            getSourceId() >> sourceId
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.CREATE
        }

        when:
        def localfile = new File(gitdir, "blah-xyz.xml")
        def result = plugin.jobChanged(event, jobref)

        then:
        localfile.exists()
        localfile.text == 'newcontent'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.CREATE_NEEDED

        where:
        sourceId | expectId
        null     | 'xyz'
        '123'    | '123'
    }

    def "job change modify-rename removes old and writes new file"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')
        def localnewfile = new File(gitdir, 'blah2-xyz.xml')

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, _,_) >> { args ->
                args[1].write('newcontent'.bytes)
                return 10
            }
        }
        def origref = Stub(JobExportReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah2'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> origref
            getJobReference() >> jobref
            getEventType() >> theEventType
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        !localfile.exists()
        localnewfile.exists()
        localnewfile.text == 'newcontent'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.EXPORT_NEEDED

        where:
        theEventType                                    | _
        JobChangeEvent.JobChangeEventType.MODIFY_RENAME | _
    }
    def "job change modify-rename removes old and writes new file using sourceId"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir,[exportUuidBehavior: 'original',pathTemplate: '${job.group}${job.name}-${job.sourceId}.xml'])

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def ctxt = Mock(ScmOperationContext) {
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        def commit = addCommitFile(gitdir, plugin.git, 'blah-abc.xml', 'blah')
        def localfile = new File(gitdir, 'blah-abc.xml')
        def localnewfile = new File(gitdir, 'blah2-abc.xml')

        def serializer = Mock(JobSerializer) {
            1 * serialize('xml', _, false,'abc') >> { args ->
                args[1].write('newcontent'.bytes)
                return 10
            }
        }
        def origref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getSourceId() >> 'abc'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah2'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getSourceId() >> 'abc'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Mock(JobChangeEvent) {
            getOriginalJobReference() >> origref
            getJobReference() >> jobref
            getEventType() >> theEventType
        }

        when:
        def result = plugin.jobChanged(event, jobref)

        then:
        !localfile.exists()
        localnewfile.exists()
        localnewfile.text == 'newcontent'
        plugin.jobStateMap['xyz'] != null
        result != null
        result.synchState == SynchState.EXPORT_NEEDED

        where:
        theEventType                                    | _
        JobChangeEvent.JobChangeEventType.MODIFY_RENAME | _
    }


    def "fix cluster status with new files behind"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)
        //create a git dir
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'blah-abc.xml', 'blah')
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        git = createGit(origindir)
        addCommitFile(origindir, git, 'blah-abc.xml', 'blah2')
        git.push()
        git.close()

        def gitScm = openGit(gitdir)
        plugin.fetchFromRemote(context, gitScm)


        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'abc'
            getSourceId() >> 'xyz'
            getScmImportMetadata() >> [commitId:'a']
        }

        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status != null
        status.deleted
        status.deleted.size() == 1
        status.deleted[0]=='a/b/name-abc.xml'
    }

    def "fix cluster status with clean status"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)

        //create a git dir
        def git = createGit(origindir)

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'abc'
            getSourceId() >> 'xyz'
            getScmImportMetadata() >> [:]
        }

        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status != null
        status.deleted.size() == 0
        status.restored.size() == 0

    }
    def "fix cluster status with modified status"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)

        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah')
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah2')
        git.push()
        git.close()

        def gitScm = openGit(gitdir)
        plugin.fetchFromRemote(context, gitScm)

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'abc'
            getSourceId() >> 'xyz'
            getScmImportMetadata() >> [commitId:'a']
        }

        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status != null
        status.deleted.size() == 0
        status.restored.size() == 1

    }

    def "cluster fix continues when the automatic pull fails"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah')
        git.close()
        def failure = new ScmPluginException(
                'Could not access the Git repository. See the server log for details.',
                new TransportException('https', new IOException('config'))
        )
        def plugin = new GitExportPlugin(config) {
            @Override
            PullResult gitPull(ScmOperationContext operationContext, Git git1 = null) {
                throw failure
            }
        }
        plugin.initialize(Mock(ScmOperationContext))

        git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah2')
        git.push()
        git.close()

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'abc'
            getScmImportMetadata() >> [:]
        }

        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status.pull
        status.error == failure
    }

    def "cluster fix continues when the automatic pull fails with a credential-bearing transport error"() {
        given: "remoteAccessFailure (what gitPull really calls) redacts a transport failure's" +
                " message - this confirms its redacted cause still satisfies" +
                " keepClusterPullFailure's causedBy(e, GitAPIException) check, so cluster" +
                " alignment records the failure and continues instead of rethrowing it"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah')
        git.close()
        def plugin = new GitExportPlugin(config) {
            @Override
            PullResult gitPull(ScmOperationContext operationContext, Git git1 = null) {
                throw remoteAccessFailure(
                        'Failed pull from the repository',
                        new TransportException(
                                'fatal: repository https://user:secret@example.com/repo.git not found'
                        )
                )
            }
        }
        plugin.initialize(Mock(ScmOperationContext))

        git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah2')
        git.push()
        git.close()

        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'abc'
            getScmImportMetadata() >> [:]
        }

        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status.pull
        status.error != null
        !status.error.message.contains('secret')
    }

    def "cluster fix still fails when the automatic pull fails for another reason"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah')
        git.close()
        def failure = new ScmPluginException('other', new IllegalStateException('nope'))
        def plugin = new GitExportPlugin(config) {
            @Override
            PullResult gitPull(ScmOperationContext operationContext, Git git1 = null) {
                throw failure
            }
        }
        plugin.initialize(Mock(ScmOperationContext))

        git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/name-abc.xml', 'blah2')
        git.push()
        git.close()

        when:
        plugin.clusterFixJobs(context, [])

        then:
        def thrown = thrown(ScmPluginException)
        thrown.is(failure)
    }


    def "get job status, does not exist in repo, respect serialize true"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior:  'remove'])

        //create a git dir
        def git = createGit(origindir)

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        when:
        def status = plugin.getJobStatus(jobref, null, true)

        then:
        status != null
        status.synchState == SynchState.CREATE_NEEDED
        status.commit == null
        1 * serializer.serialize('xml', _, (false), null) >> { args ->
            args[1].write('data'.bytes)
        }
        0 * serializer.serialize(*_)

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
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior:  'remove'])

        //create a git dir
        def git = createGit(origindir)

        git.close()
        def common = Mock(Common){
            getSshPrivateKeyPath() >> 'keys/test'
        }
        def plugin = new GitExportPlugin(config)
        plugin.setCommonConfig(common)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        hasAccess = plugin.userHasAccessToKeyOrPassword(scmOperationContext)

        then:
        hasAccess !== null

        where:
        userAccess | hasAccess
        true       | true
        false      | false

    }

    def "get job status, does not exist in repo, respect serialize false"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior:  'remove'])

        //create a git dir
        def git = createGit(origindir)

        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        when:
        def status = plugin.getJobStatus(jobref, null, false)

        then:
        status != null
        status.synchState == SynchState.CREATE_NEEDED
        status.commit == null
        0 * serializer.serialize('xml', _, (false), null) >> { args ->
            args[1].write('data'.bytes)
        }
        0 * serializer.serialize(*_)

    }

    def "get status pull automatically"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [fetchAutomatically: 'true',
                                                             pullAutomatically: 'true'])

        //create a git dir
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        def status = plugin.getStatus(Mock(ScmOperationContext))

        then:
        status!=null
        status.state==SynchState.CLEAN
        status.message=='Automatic pull from the repository failed: Failed pull from the repository: Remote origin did not advertise Ref for branch master. This Ref may not exist in the remote or may be hidden by permission settings.'
    }

    def "initialize plugin with unknown branch without create config"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create dev branch
        def git2 = openGit(origindir)
        git2.branchCreate().setName('dev').call()
        git2.checkout().setName('dev').call()
        def commit2 = addCommitFile(origindir, git2, 'testcommit.txt', 'blee')
        git2.close()

        Export config2 = createTestConfig(gitdir, origindir,[
                branch:'dev2'
        ])
        def plugin = new GitExportPlugin(config2)

        when:
        plugin.initialize(context)

        then:
        ScmPluginException e = thrown()
        e.message=="Failed cloning the repository: Remote branch 'dev2' not found in upstream origin"
    }

    def "setup is a no-op on an already-initialized plugin, so cloneOrCreate never reruns against a live repo"() {
        given: "cloneOrCreate's repo.close() calls only ever run inside setup(), guarded by `inited`," +
                " on an instance the host hasn't published yet (ScmService's factory always constructs a" +
                " fresh plugin per load, before registering it where getStatus()/jobChanged()/actions can" +
                " reach it). If that guard were ever lost, a second setup() call on an already-published," +
                " in-use instance could close its live repo/git fields out from under a concurrent status" +
                " refresh or action - this locks in the guard that prevents it."
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def repoAfterFirstSetup = plugin.repo
        def gitAfterFirstSetup = plugin.git

        when: "initialize (setup) is called again on the same, already-inited instance"
        plugin.initialize(Mock(ScmOperationContext))

        then: "it's a no-op - the live repo/git fields are untouched, not closed and replaced"
        plugin.repo.is(repoAfterFirstSetup)
        plugin.git.is(gitAfterFirstSetup)
    }

    def "initialize plugin creates branch when branch does not exist on remote"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        Export config2 = createTestConfig(gitdir, origindir, [
                branch      : 'dev2',
                createBranch: 'true',
                baseBranch  : 'master'
        ])
        def context = Mock(ScmOperationContext)

        when:
        new GitExportPlugin(config2).initialize(context)

        then:
        noExceptionThrown()
        def remoteGit = openGit(origindir)
        def remoteBranches = remoteGit.branchList().call().collect { it.name }
        remoteGit.close()
        remoteBranches.contains('refs/heads/dev2')
    }

    def "initialize plugin with unknown branch with create config"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create dev branch
        def git2 = openGit(origindir)
        git2.branchCreate().setName('dev').call()
        git2.checkout().setName('dev').call()
        def commit2 = addCommitFile(origindir, git2, 'testcommit.txt', 'blee')
        git2.close()

        Export config2 = createTestConfig(gitdir, origindir,[
                branch:'dev2',
                createBranch:'true',
                baseBranch: 'dev'

        ])
        def plugin = new GitExportPlugin(config2)

        when:
        plugin.initialize(context)

        then:
        noExceptionThrown()
        def remoteGit = openGit(origindir)
        def remoteBranches = remoteGit.branchList().call().collect { it.name }
        remoteGit.close()
        remoteBranches.contains('refs/heads/dev2')

    }

    def "re initialize with createBranch keeps uncommitted files when already on export branch"() {
        given: "SCM export with Create Branch enabled and Branch != Base Branch"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        Export exportConfig = createTestConfig(gitdir, origindir, [
                branch      : 'dev2',
                createBranch: 'true',
                baseBranch  : 'master'
        ])
        new GitExportPlugin(exportConfig).initialize(Mock(ScmOperationContext))

        // serialized-but-uncommitted job files, as written by the export plugin
        def pendingJob = new File(gitdir, 'a-job.xml')
        pendingJob << '<job>modified</job>'
        def tracked = new File(gitdir, 'testcommit.txt')
        tracked << '\nlocal edit'

        when: "ScmLoader creates a new plugin instance and initializes again"
        def plugin = new GitExportPlugin(exportConfig)
        plugin.initialize(Mock(ScmOperationContext))

        then: "workdir is not wiped; local job changes remain visible for export"
        pendingJob.exists()
        pendingJob.text == '<job>modified</job>'
        tracked.exists()
        tracked.text.contains('local edit')
        plugin.branch == 'dev2'
        openGit(gitdir).repository.getFullBranch() == 'refs/heads/dev2'
    }

    def "initialize plugin with create config does not recreate branch when it already exists on remote"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        // pre-create dev2 on the remote with a distinct tip commit
        git.branchCreate().setName('dev2').call()
        git.checkout().setName('dev2').call()
        def dev2Commit = addCommitFile(origindir, git, 'dev2-marker.txt', 'only on dev2')
        def dev2TipBefore = dev2Commit.name()
        git.close()
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        Export config2 = createTestConfig(gitdir, origindir, [
                branch      : 'dev2',
                createBranch: 'true',
                baseBranch  : 'master'
        ])
        def plugin = new GitExportPlugin(config2)
        def context = Mock(ScmOperationContext)

        when:
        plugin.initialize(context)

        then:
        noExceptionThrown()
        plugin.branch == 'dev2'
        def remoteGit = openGit(origindir)
        def dev2TipAfter = remoteGit.repository.resolve('refs/heads/dev2').name
        remoteGit.close()
        dev2TipAfter == dev2TipBefore
    }

    def "initialize plugin with unknown branch with create config and bad remote"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        def commit = addCommitFile(origindir, git, 'testcommit.txt', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        //add loose file in working dir
        def testfile=new File(gitdir,'test-file')
        testfile<<'test'


        //create dev branch
        def git2 = openGit(origindir)
        git2.branchCreate().setName('dev').call()
        git2.checkout().setName('dev').call()
        def commit2 = addCommitFile(origindir, git2, 'testcommit.txt', 'blee')
        git2.close()

        Export config2 = createTestConfig(gitdir, origindir,[
                branch:'dev2',
                createBranch:'true',
                baseBranch: 'wrong'
        ])
        def plugin = new GitExportPlugin(config2)

        when:
        plugin.initialize(context)

        then:
        ScmPluginException e = thrown()
        e.message == "Non existent remote branch: wrong"
    }

    def "refresh status should re-serialize job if stored commit is different than local commit"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')
        git.close()

        def context = Mock(ScmOperationContext)

        //first init with origin1
        new GitExportPlugin(config).initialize(Mock(ScmOperationContext))

        def plugin = new GitExportPlugin(config)
        plugin.initialize(context)

        def outfile = new File(origindir, 'a/b/testjob-xyz.xml')
        AtomicLong latch = new AtomicLong(-1)
        plugin.fileSerializeRevisionCounter.putIfAbsent(outfile, latch)

        def sourceId = "123"
        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getSourceId() >> sourceId
            getVersion()>>1L
            getScmImportMetadata()>>["commitId":"123"]
            getJobSerializer() >> serializer

        }
        def originalPath = 'a/b/testjob-xyz.xml'

        when:
        def result = plugin.refreshJobStatus(jobref,originalPath )

        then:
        1 * serializer.serialize('xml', !null, true, null) >> { args ->
            args[1].write('data'.bytes)
        }

        result !=null
        result.synch ==SynchState.EXPORT_NEEDED

    }

    def "get job status, force  re-serialize if stored commit is different than local commit "() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        //create a git dir
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')

        git.close()

        def context = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(context)

        git = createGit(origindir)
        addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah2')
        git.push()
        git.close()

        def gitScm = openGit(gitdir)
        plugin.fetchFromRemote(context, gitScm)

        def outfile = new File(origindir, 'a/b/testjob-xyz.xml')
        AtomicLong latch = new AtomicLong(-1)
        plugin.fileSerializeRevisionCounter.putIfAbsent(outfile, latch)

        def jobId = "xyz"
        def commit = plugin.lastCommitForPath('a/b/testjob-xyz.xml')

        plugin.jobStateMap[jobId]= [id:jobId, ident: "${jobId}:1:${commit.name}:true", "synch": SynchState.CLEAN]

        def serializer = Mock(JobSerializer)
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'testjob'
            getGroupPath() >> 'a/b'
            getId() >> jobId
            getSourceId() >> "123"
            getVersion()>>1L
            getScmImportMetadata()>>["commitId":"123"]
            getJobSerializer() >> serializer
        }
        when:
        def status = plugin.clusterFixJobs(context, [jobref])

        then:
        status != null
        status.restored != null
        status.restored.size() == 1
        1 * serializer.serialize('xml', !null, _, null) >> { args ->
            args[1].write('data'.bytes)
        }
        0 * serializer.serialize(*_)

    }

    def "init job status sets loading status"(){
        given:
            def gitdir = new File(tempdir, 'scm')
            def origindir = new File(tempdir, 'origin')
            Export config = createTestConfig(gitdir, origindir)
            //create a git dir
            def git = createGit(origindir)
            addCommitFile(origindir, git, 'a/b/testjob-xyz.xml', 'blah')

            git.close()

            def plugin = new GitExportPlugin(config)
            plugin.initialize(Mock(ScmOperationContext))
            def jobrefs = [
                 Stub(JobExportReference) {
                    getJobName() >> 'name'
                    getGroupPath() >> 'a/b'
                    getId() >> 'xyz'
                    getVersion() >> 1
                }
            ]
        when:
            plugin.initJobsStatus(jobrefs)
        then: "job synch state is loading"
            plugin.jobStateMap['xyz'].synch==SynchState.LOADING
            plugin.jobStateMap['xyz'].id=='xyz'
            plugin.jobStateMap['xyz'].version==1


    }

    def "init job status synchronizes the check and insert on the job-state map"() {
        given:
        def plugin = new GitExportPlugin(Mock(Export))
        plugin.jobStateMap = new MonitorCheckedMap<String, Map>()
        def jobrefs = [
                Stub(JobExportReference) {
                    getId() >> 'xyz'
                    getVersion() >> 1
                }
        ]

        when:
        plugin.initJobsStatus(jobrefs)

        then:
        plugin.jobStateMap['xyz'].synch == SynchState.LOADING
    }

    def "Should delete directory if this exists no matter the OS"(){
        given:
            def gitdir = new File(tempdir, 'scm')
            def origindir = new File(tempdir, 'origin')
            Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
            ScmOperationContext context = Mock(ScmOperationContext)
            //create a git dir
            def git = createGit(origindir)
            addCommitFile(origindir, git, 'blah-abc.xml', 'blah')
            git.close()
            def plugin = new GitExportPlugin(config)
            plugin.initialize(Mock(ScmOperationContext))
            File base = new File(config.dir)

        when:
            plugin.totalClean()

        then:
            !base.exists()
    }

    def "Directory should not exists and should not call FileUtils.Delete method"(){
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir, [exportUuidBehavior: 'preserve'])
        ScmOperationContext context = Mock(ScmOperationContext)
        //create a git dir
        def git = createGit(origindir)
        addCommitFile(origindir, git, 'blah-abc.xml', 'blah')
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        File base = new File("/test")

        when:
        plugin.totalClean()

        then:
        !base.exists()
        0 * FileUtils.delete(_, _)
    }

    def "cleanJobStatusCache refreshes stale cached status after commit"() {
        given:

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)

        //create a git dir
        def git = createGit(origindir)
        git.close()

        def userInfo = Mock(ScmUserInfo)
        def ctxt = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
        }

        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def localfile = new File(gitdir, 'blah-xyz.xml')
        localfile << 'newtext'

        def serializer = Mock(JobSerializer) {
            _ * serialize('xml', _, _, _) >> { args -> args[1].write('newtext'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }

        //populate the cache with the pre-commit "modified" status, as a real status check would
        def preCommitStatus = plugin.getJobStatus(jobref)

        when:
        def input = [message: "commit message", push: 'false']
        def result = plugin.export(ctxt, GitExportPlugin.JOB_COMMIT_ACTION_ID, [jobref] as Set, [] as Set, input)

        then:
        preCommitStatus.synchState == SynchState.EXPORT_NEEDED
        result.success
        //the cached status must be refreshed to reflect the commit, not left stale as EXPORT_NEEDED
        plugin.jobStateMap['xyz'].synch == SynchState.CLEAN
    }

    def "cleanJobStatusCache refreshes a job whose cached status still looks valid"() {
        given: "a committed job with a CLEAN status cached"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def ctxt = Mock(ScmOperationContext)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(ctxt)
        addCommitFile(gitdir, plugin.git, 'blah-xyz.xml', 'blah')
        def serializer = Stub(JobSerializer) {
            serialize('xml', _, _, _) >> { args -> args[1].write('blah'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        assert plugin.getJobStatus(jobref).synchState == SynchState.CLEAN

        when: "working-tree state the cache key does not capture changes (version, last commit and file existence are the same)"
        new File(gitdir, 'blah-xyz.xml') << 'changed'
        plugin.cleanJobStatusCache([jobref] as Set)

        then: "the entry is refreshed rather than kept because it still looks valid"
        plugin.jobStateMap['xyz'].synch == SynchState.EXPORT_NEEDED
    }

    def "a job whose refresh fails does not leave the remaining jobs of the batch stuck loading"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        def git = createGit(origindir)
        git.close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def failure = new IllegalStateException('refresh failed')
        def bad = Stub(JobScmReference) {
            getId() >> '123'
            getVersion() >> 1L
            getJobName() >> { throw failure }
        }
        def good = Stub(JobScmReference) {
            getId() >> 'xyz'
            getVersion() >> 1L
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getJobSerializer() >> Stub(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }
        def jobs = [bad, good]
        plugin.initJobsStatus(jobs)

        when:
        plugin.refreshJobsStatus(jobs)

        then: "the first failure is still reported to the caller"
        def thrown = thrown(IllegalStateException)
        thrown.is(failure)

        and: "the later job was refreshed instead of left on its loading placeholder"
        plugin.jobStateMap['xyz'].synch == SynchState.CREATE_NEEDED

        and: "the failed job's placeholder is gone, so a later request retries"
        plugin.jobStateMap['123'] == null

        and: "the bulk-load flag is released"
        !plugin.bulkStatusLoading
    }

    def "a DELETE that lands while the refresh is writing the job file is not undone by that write"() {
        given: "a refresh that has passed its ownership check and is paused inside serialize()"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def entered = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args ->
                entered.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                args[1].write('data'.bytes)
            }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def refresher = Thread.start { try { plugin.getJobStatus(jobref) } catch (Throwable t) { failures.compareAndSet(null, t) } }
        assert entered.await(30, java.util.concurrent.TimeUnit.SECONDS)
        //another refresh resetting the job's revision counter must not free DELETE from the lock
        plugin.resetFileCounterFor(plugin.mapper.fileForJob(jobref))

        when: "the job is deleted while that write is still in progress, then the write finishes"
        def deleter = Thread.start { try { plugin.jobChanged(event, jobref) } catch (Throwable t) { failures.compareAndSet(null, t) } }
        //bounded wait: unfixed, the DELETE completes here; fixed, it blocks on the file's lock
        deleter.join(500)
        release.countDown()
        refresher.join(30000)
        deleter.join(30000)

        then: "the deleted job's file is gone and its status is not cached"
        !refresher.alive
        !deleter.alive
        //a worker thread's exception never reaches Spock on its own
        failures.get() == null
        !localfile.exists()
        plugin.jobStateMap['xyz'] == null
    }

    def "a DELETE that lands while a direct serialize is writing the job file is not undone by that write"() {
        given: "a writer outside the refresh path (as getFileDiff and job modify events use) paused inside its serializer"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def entered = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args ->
                entered.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                args[1].write('data'.bytes)
            }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def writer = Thread.start { try { plugin.serialize(jobref, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) } }
        assert entered.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted while that write is still in progress, then the write finishes"
        def deleter = Thread.start { try { plugin.jobChanged(event, jobref) } catch (Throwable t) { failures.compareAndSet(null, t) } }
        //bounded wait: unfixed, the DELETE completes here; fixed, it blocks on the file's lock
        deleter.join(500)
        release.countDown()
        writer.join(30000)
        deleter.join(30000)

        then: "the deleted job's file is gone"
        !writer.alive
        !deleter.alive
        failures.get() == null
        !localfile.exists()
    }

    def "a writer that began before a DELETE does not recreate the file once the DELETE has finished"() {
        given: "a direct writer (as getFileDiff and job modify events use) paused while resolving its target, before the file lock"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'stale-writer') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def localfile = new File(gitdir, 'blah-xyz.xml')

        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def writer = new Thread({
            try { plugin.serialize(jobref, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-writer')
        writer.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted completely, then the stale writer resumes"
        plugin.jobChanged(event, jobref)
        //kept while a writer older than the DELETE is still running: one record for the file, one for the job
        assert plugin.deletionRecordCount() == 2
        //another writer (for a different job) that began after the DELETE finishes while the stale one waits;
        //the record must survive it, including when the stale writer began at epoch zero
        def other = Stub(JobScmReference) {
            getJobName() >> 'other'
            getGroupPath() >> ''
            getId() >> 'abc'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        plugin.serialize(other, 'xml', true, false)
        assert plugin.deletionRecordCount() == 2
        proceed.countDown()
        writer.join(30000)

        then: "the stale writer does not bring the file back, and the deletion record is retired once it is done"
        !writer.alive
        failures.get() == null
        !localfile.exists()
        plugin.deletionRecordCount() == 0

        when: "a write that begins after the DELETE (the job was re-created) still goes through"
        plugin.serialize(jobref, 'xml', true, false)

        then:
        localfile.exists()
    }

    def "a writer targeting a job's old path does not recreate it after the job was deleted at its new path"() {
        given: "a writer paused while it resolves the job's old path, as after a rename"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        def oldFile = new File(gitdir, 'old-xyz.xml')
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'stale-writer') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                        return oldFile
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'new'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent event = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def writer = new Thread({
            try { plugin.serialize(jobref, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-writer')
        writer.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted at its current path, then the writer resumes on the old one"
        plugin.jobChanged(event, jobref)
        proceed.countDown()
        writer.join(30000)

        then: "the old path is not recreated"
        !writer.alive
        failures.get() == null
        !oldFile.exists()
    }

    def "an old-path writer deleted mid-write does not leave a revision counter that skips a later write"() {
        given: "a writer to the job's old path paused inside its serializer"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def inside = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def oldFile = new File(gitdir, 'old-xyz.xml')
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args ->
                if (Thread.currentThread().name == 'old-writer') {
                    inside.countDown()
                    proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                args[1].write('data'.bytes)
            }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'new'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def writer = new Thread({
            try { plugin.serialize(jobref, 'xml', true, false, oldFile) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'old-writer')
        writer.start()
        assert inside.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is recorded deleted (at its new path) while the writer is mid-write, then the writer finishes"
        plugin.markJobDeleted('xyz')
        proceed.countDown()
        writer.join(30000)

        then: "its output is removed and no revision counter is left for the path"
        !writer.alive
        failures.get() == null
        !oldFile.exists()
        plugin.fileSerializeRevisionCounter[oldFile] == null

        when: "the job is later recreated at the old path with the same version"
        plugin.serialize(jobref, 'xml', true, false, oldFile)

        then: "the write is not skipped"
        oldFile.exists()
    }

    def "a rename away from a path rejects an older revision's writer but not a newer revision's"() {
        given: "writers for revisions 2 and 3 of one job, both paused before the file lock on the same path"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def at2 = new java.util.concurrent.CountDownLatch(1)
        def at3 = new java.util.concurrent.CountDownLatch(1)
        def go2 = new java.util.concurrent.CountDownLatch(1)
        def go3 = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev2') {
                        at2.countDown(); go2.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    } else if (Thread.currentThread().name == 'rev3') {
                        at3.countDown(); go3.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser2 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev2'.bytes) } }
        def ser3 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev3'.bytes) } }
        def job2 = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 2L; getJobSerializer() >> ser2
        }
        def job3 = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 3L; getJobSerializer() >> ser3
        }
        def fileA = new File(gitdir, 'blah-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t2 = new Thread({ try { plugin.serialize(job2, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) } }, 'rev2')
        def t3 = new Thread({ try { plugin.serialize(job3, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) } }, 'rev3')
        t2.start(); t3.start()
        assert at2.await(30, java.util.concurrent.TimeUnit.SECONDS)
        assert at3.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "revision 2 moves the job away from this path while both writers wait"
        plugin.markFileMovedAway(fileA, 2L)
        go2.countDown()
        t2.join(30000)

        then: "the revision 2 writer is stale and writes nothing"
        !t2.alive
        !fileA.exists()

        when: "the revision 3 writer (the job moved back) resumes"
        go3.countDown()
        t3.join(30000)

        then: "it is not rejected by the rename's record"
        !t3.alive
        failures.get() == null
        fileA.text == 'rev3'
    }

    def "an older rename finishing late does not lower the retained removal revision"() {
        given: "revision 3's writer paused before the lock while moves away from A are recorded as 4 then 2"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def at3 = new java.util.concurrent.CountDownLatch(1)
        def go3 = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev3') {
                        at3.countDown(); go3.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser3 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev3'.bytes) } }
        def job3 = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 3L; getJobSerializer() >> ser3
        }
        def fileA = new File(gitdir, 'blah-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t3 = new Thread({ try { plugin.serialize(job3, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) } }, 'rev3')
        t3.start()
        assert at3.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "revision 4 moves away first, then the older revision 2 finishes"
        plugin.markFileMovedAway(fileA, 4L)
        plugin.markFileMovedAway(fileA, 2L)
        go3.countDown()
        t3.join(30000)

        then: "revision 3 is still older than the strongest removal (4) and writes nothing"
        !t3.alive
        failures.get() == null
        !fileA.exists()
    }

    def "a plain deletion is not weakened by a later rename record"() {
        given: "revision 5's writer paused before the lock"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def at = new java.util.concurrent.CountDownLatch(1)
        def go = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev5') {
                        at.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev5'.bytes) } }
        def job = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 5L; getJobSerializer() >> ser
        }
        def fileA = new File(gitdir, 'blah-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t = new Thread({ try { plugin.serialize(job, 'xml', true, false) } catch (Throwable x) { failures.compareAndSet(null, x) } }, 'rev5')
        t.start()
        assert at.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the file is deleted, then an older rename records a move away"
        plugin.markFileDeleted(fileA)
        plugin.markFileMovedAway(fileA, 2L)
        go.countDown()
        t.join(30000)

        then: "the deletion still rejects the writer whatever its revision"
        !t.alive
        failures.get() == null
        !fileA.exists()
    }

    def "the newest-move guard outlives the writers that were running when it was noted"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def fileA = new File(gitdir, 'a-xyz.xml')

        when: "revision 3's move to A is noted and its writer finishes, leaving the plugin idle"
        plugin.asWriter { plugin.noteLatestPath('xyz', 3L, fileA) }
        plugin.asWriter { }

        then: "a handler for an older move that registers now still recognises A as the newest destination"
        plugin.isLatestPath('xyz', fileA)

        when: "an older move is noted afterwards"
        plugin.asWriter { plugin.noteLatestPath('xyz', 2L, new File(gitdir, 'b-xyz.xml')) }

        then: "it does not replace the newest"
        plugin.isLatestPath('xyz', fileA)
    }

    def "deleting a job forgets its move ordering so a recreated job's renames are not skipped"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def fileA = new File(gitdir, 'a-xyz.xml')
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'a'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 10L
        }
        plugin.asWriter { plugin.noteLatestPath('xyz', 10L, fileA) }

        when: "the job is deleted"
        plugin.jobChanged(Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }, jobref)

        then: "its ordering record is gone"
        plugin.latestMoveEntryCount() == 0

        when: "the recreated job (versions restart at 1) renames away from A"
        plugin.asWriter { plugin.noteLatestPath('xyz', 1L, new File(gitdir, 'b-xyz.xml')) }

        then: "A is no longer treated as the newest destination, so its source is removed"
        !plugin.isLatestPath('xyz', fileA)
    }

    def "a delayed older rename handler does not recreate its obsolete destination after a newer move finished"() {
        given: "B to C (revision 3) has already completed; A to B (revision 2) only now enters"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def ref = { String name, long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> name; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        def move = { from, to ->
            Stub(JobChangeEvent) {
                getOriginalJobReference() >> from
                getJobReference() >> to
                getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
            }
        }
        def a1 = ref('a', 1); def b2 = ref('b', 2); def c3 = ref('c', 3)
        def fileA = new File(gitdir, 'a-xyz.xml')
        def fileB = new File(gitdir, 'b-xyz.xml')
        def fileC = new File(gitdir, 'c-xyz.xml')
        fileB.text = 'rev2'
        fileA.text = 'rev1'
        plugin.jobChanged(move(b2, c3), c3)

        when: "the delayed older handler runs"
        plugin.jobChanged(move(a1, b2), b2)

        then: "B is not recreated, the obsolete source A is removed, and C stays"
        !fileB.exists()
        !fileA.exists()
        fileC.text == 'rev3'
    }

    def "a rename paused before a DELETE and recreation does not remove the recreated job's file or restore its move record"() {
        given: "a rename A to B (version 10) paused in its first file lookup"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def entered = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'stale-rename') {
                        entered.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ref = { String name, long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> name; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        def a9 = ref('a', 9); def b10 = ref('b', 10)
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def rename = Stub(JobChangeEvent) {
            getOriginalJobReference() >> a9
            getJobReference() >> b10
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }
        def t = new Thread({ try { plugin.jobChanged(rename, b10) } catch (Throwable x) { failures.compareAndSet(null, x) } }, 'stale-rename')
        t.start()
        assert entered.await(30, java.util.concurrent.TimeUnit.SECONDS)
        def fileA = new File(gitdir, 'a-xyz.xml')

        when: "the job is deleted and recreated at A (versions restart), then the stale rename resumes"
        plugin.jobChanged(Stub(JobChangeEvent) {
            getOriginalJobReference() >> a9
            getJobReference() >> a9
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }, a9)
        fileA.text = 'recreated'
        release.countDown()
        t.join(30000)

        then: "the recreated job's file is untouched and no stale move record survives"
        !t.alive
        failures.get() == null
        fileA.text == 'recreated'
        plugin.latestMoveEntryCount() == 0
    }

    def "a rename record does not advance a retained DELETE record, so a newer revision written after the recreation is not blocked"() {
        given: "an older writer keeps A's deletion record retained, and a revision 3 writer began after the recreation"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def holding = new java.util.concurrent.CountDownLatch(1)
        def releaseHolder = new java.util.concurrent.CountDownLatch(1)
        def holder = new Thread({ plugin.asWriter { holding.countDown(); releaseHolder.await(30, java.util.concurrent.TimeUnit.SECONDS) } }, 'holder')
        holder.start()
        assert holding.await(30, java.util.concurrent.TimeUnit.SECONDS)
        def fileA = new File(gitdir, 'blah-xyz.xml')
        plugin.markFileDeleted(fileA)

        def at3 = new java.util.concurrent.CountDownLatch(1)
        def go3 = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev3') {
                        at3.countDown(); go3.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser3 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev3'.bytes) } }
        def job3 = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 3L; getJobSerializer() >> ser3
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t3 = new Thread({ try { plugin.serialize(job3, 'xml', true, false) } catch (Throwable x) { failures.compareAndSet(null, x) } }, 'rev3')
        t3.start()
        assert at3.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "revision 2's rename away from A is recorded after the revision 3 writer began, then it resumes"
        plugin.markFileMovedAway(fileA, 2L)
        go3.countDown()
        t3.join(30000)

        then: "the revision 3 write is accepted: only a rename at revision 3 or later could block it"
        !t3.alive
        failures.get() == null
        fileA.text == 'rev3'

        cleanup:
        releaseHolder.countDown()
        holder.join(30000)
    }

    def "a retained rename revision does not outlive the job's DELETE, so a recreated job's overlapping renames are not blocked"() {
        given: "an older writer keeps records retained; A's rename record for the job at version 10, then the job is deleted"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def holding = new java.util.concurrent.CountDownLatch(1)
        def releaseHolder = new java.util.concurrent.CountDownLatch(1)
        def holder = new Thread({ plugin.asWriter { holding.countDown(); releaseHolder.await(30, java.util.concurrent.TimeUnit.SECONDS) } }, 'holder')
        holder.start()
        assert holding.await(30, java.util.concurrent.TimeUnit.SECONDS)
        def fileA = new File(gitdir, 'blah-xyz.xml')
        plugin.markFileMovedAway(fileA, 10L, 'xyz')
        plugin.markJobDeleted('xyz')

        def at3 = new java.util.concurrent.CountDownLatch(1)
        def go3 = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev3') {
                        at3.countDown(); go3.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser3 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev3'.bytes) } }
        def job3 = Stub(JobScmReference) {
            getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 3L; getJobSerializer() >> ser3
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def t3 = new Thread({ try { plugin.serialize(job3, 'xml', true, false) } catch (Throwable x) { failures.compareAndSet(null, x) } }, 'rev3')
        t3.start()
        assert at3.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the recreated job's version 2 rename away from A is recorded, then the version 3 writer resumes"
        plugin.markFileMovedAway(fileA, 2L, 'xyz')
        go3.countDown()
        t3.join(30000)

        then: "version 3 is accepted: the version 10 of the deleted lifecycle is not carried over"
        !t3.alive
        failures.get() == null
        fileA.text == 'rev3'

        cleanup:
        releaseHolder.countDown()
        holder.join(30000)
    }

    def "a writer older than the newest move is rejected even at the newest destination"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def fileA = new File(gitdir, 'blah-xyz.xml')
        def ref = { long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> 'blah'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        plugin.asWriter { plugin.noteLatestPath('xyz', 3L, fileA) }

        when: "an older revision writes to the newest destination"
        plugin.serialize(ref(1L), 'xml', true, false)

        then: "it is rejected"
        !fileA.exists()

        when: "the newest revision writes there"
        plugin.serialize(ref(3L), 'xml', true, false)

        then: "it is accepted"
        fileA.text == 'rev3'
    }

    def "a DELETE and recreated writer cannot slip between a rename's guard and its removal record"() {
        given: "a rename A to B (version 10) that is paused just before it records the removal of A"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def inHook = new java.util.concurrent.CountDownLatch(1)
        def releaseRename = new java.util.concurrent.CountDownLatch(1)
        def plugin = new GitExportPlugin(config) {
            @Override
            protected void markFileMovedAway(File file, long revision, String jobId) {
                if (Thread.currentThread().name == 'rename') {
                    inHook.countDown(); releaseRename.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                super.markFileMovedAway(file, revision, jobId)
            }
        }
        plugin.initialize(Mock(ScmOperationContext))
        def ref = { String name, long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> name; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        def a9 = ref('a', 9); def b10 = ref('b', 10); def a1 = ref('a', 1)
        def fileA = new File(gitdir, 'a-xyz.xml')
        fileA.text = 'old'
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def rename = new Thread({
            try {
                plugin.jobChanged(Stub(JobChangeEvent) {
                    getOriginalJobReference() >> a9
                    getJobReference() >> b10
                    getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
                }, b10)
            } catch (Throwable x) { failures.compareAndSet(null, x) }
        }, 'rename')
        rename.start()
        assert inHook.await(30, java.util.concurrent.TimeUnit.SECONDS)

        and: "the job is deleted on another thread, as DELETE does under the status-map lock"
        def deleter = new Thread({
            try { synchronized (plugin.jobStateMap) { plugin.markJobDeleted('xyz') } } catch (Throwable x) { failures.compareAndSet(null, x) }
        }, 'deleter')
        deleter.start()
        deleter.join(1500)

        and: "a recreated job's writer registers right after the DELETE, when the DELETE could complete"
        def registered = new java.util.concurrent.CountDownLatch(1)
        def goWriter = new java.util.concurrent.CountDownLatch(1)
        def startWriter = {
            def w = new Thread({
                try {
                    plugin.asWriter { registered.countDown(); goWriter.await(30, java.util.concurrent.TimeUnit.SECONDS); plugin.serialize(a1, 'xml', true, false) }
                } catch (Throwable x) { failures.compareAndSet(null, x) }
            }, 'writer')
            w.start()
            w
        }
        def writer = null
        if (!deleter.alive) {
            writer = startWriter()
            assert registered.await(30, java.util.concurrent.TimeUnit.SECONDS)
        }

        when: "the rename resumes and everything finishes"
        releaseRename.countDown()
        rename.join(30000)
        deleter.join(30000)
        if (writer == null) {
            writer = startWriter()
            assert registered.await(30, java.util.concurrent.TimeUnit.SECONDS)
        }
        goWriter.countDown()
        writer.join(30000)

        then: "the recreated job's writer is not rejected by a late removal record"
        !rename.alive && !deleter.alive && !writer.alive
        failures.get() == null
        fileA.text == 'rev1'
    }

    def "latest-move entries are bounded"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        (BaseGitPlugin.MAX_LATEST_MOVES + 50).times { int n ->
            plugin.noteLatestPath("id${n}".toString(), 2L, new File(gitdir, "f${n}.xml"))
        }

        then:
        plugin.latestMoveEntryCount() == BaseGitPlugin.MAX_LATEST_MOVES
    }

    def "a superseded rename handler does not delete the export a newer rename wrote"() {
        given: "rename A to B (revision 2) paused at entry, while rename B back to A (revision 3) runs"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def atEntry = new java.util.concurrent.CountDownLatch(1)
        def go = new java.util.concurrent.CountDownLatch(1)
        def paused = new java.util.concurrent.atomic.AtomicBoolean(false)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'rev2' && paused.compareAndSet(false, true)) {
                        atEntry.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ser2 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev2'.bytes) } }
        def ser3 = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write('rev3'.bytes) } }
        def refA1 = Stub(JobScmReference) {
            getJobName() >> 'a'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 1L; getJobSerializer() >> ser2
        }
        def refB2 = Stub(JobScmReference) {
            getJobName() >> 'b'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 2L; getJobSerializer() >> ser2
        }
        def refA3 = Stub(JobScmReference) {
            getJobName() >> 'a'; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> 3L; getJobSerializer() >> ser3
        }
        JobChangeEvent ev2 = Stub(JobChangeEvent) {
            getOriginalJobReference() >> refA1
            getJobReference() >> refB2
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }
        JobChangeEvent ev3 = Stub(JobChangeEvent) {
            getOriginalJobReference() >> refB2
            getJobReference() >> refA3
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }
        def fileA = new File(gitdir, 'a-xyz.xml')
        def fileB = new File(gitdir, 'b-xyz.xml')
        fileA.text = 'rev1'
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def h2 = new Thread({
            try { plugin.jobChanged(ev2, refB2) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'rev2')
        h2.start()
        assert atEntry.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the newer rename completes first, then the superseded one resumes"
        plugin.jobChanged(ev3, refA3)
        go.countDown()
        h2.join(30000)

        then: "the newer export at A survives and nothing is left at B"
        !h2.alive
        failures.get() == null
        fileA.text == 'rev3'
        !fileB.exists()
    }

    def "a rename superseded by a longer chain still removes its obsolete source"() {
        given: "A to B (revision 2) paused at entry while B to C (revision 3) completes"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def entered = [p2: new java.util.concurrent.CountDownLatch(1), p3: new java.util.concurrent.CountDownLatch(1)]
        def release = [p2: new java.util.concurrent.CountDownLatch(1), p3: new java.util.concurrent.CountDownLatch(1)]
        def seen = new java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    def n = Thread.currentThread().name
                    if (entered.containsKey(n) && seen.putIfAbsent(n, true) == null) {
                        entered[n].countDown(); release[n].await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ref = { String name, long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> name; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        def move = { from, to ->
            Stub(JobChangeEvent) {
                getOriginalJobReference() >> from
                getJobReference() >> to
                getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
            }
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def run = { String threadName, JobChangeEvent ev, ref2 ->
            def t = new Thread({ try { plugin.jobChanged(ev, ref2) } catch (Throwable x) { failures.compareAndSet(null, x) } }, threadName)
            t.start()
            t
        }
        def fileA = new File(gitdir, 'a-xyz.xml')
        def fileB = new File(gitdir, 'b-xyz.xml')
        def fileC = new File(gitdir, 'c-xyz.xml')
        fileA.text = 'rev1'
        def a1 = ref('a', 1); def b2 = ref('b', 2); def c3 = ref('c', 3)
        def h2 = run('p2', move(a1, b2), b2)
        assert entered.p2.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when:
        plugin.jobChanged(move(b2, c3), c3)
        release.p2.countDown()
        h2.join(30000)

        then: "only the newest export remains; the obsolete A is not left behind"
        !h2.alive
        failures.get() == null
        fileC.text == 'rev3'
        !fileA.exists()
        !fileB.exists()
    }

    def "a chain of renames finishing out of order keeps only the newest export"() {
        given: "A to B (2) and B to C (3) paused at entry while C to A (4) completes"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def entered = [p2: new java.util.concurrent.CountDownLatch(1), p3: new java.util.concurrent.CountDownLatch(1)]
        def release = [p2: new java.util.concurrent.CountDownLatch(1), p3: new java.util.concurrent.CountDownLatch(1)]
        def seen = new java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    def n = Thread.currentThread().name
                    if (entered.containsKey(n) && seen.putIfAbsent(n, true) == null) {
                        entered[n].countDown(); release[n].await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def ref = { String name, long ver ->
            def ser = Stub(JobSerializer) { serialize(_, _, _, _) >> { args -> args[1].write("rev${ver}".bytes) } }
            Stub(JobScmReference) {
                getJobName() >> name; getGroupPath() >> ''; getId() >> 'xyz'; getVersion() >> ver; getJobSerializer() >> ser
            }
        }
        def move = { from, to ->
            Stub(JobChangeEvent) {
                getOriginalJobReference() >> from
                getJobReference() >> to
                getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
            }
        }
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def run = { String threadName, JobChangeEvent ev, ref2 ->
            def t = new Thread({ try { plugin.jobChanged(ev, ref2) } catch (Throwable x) { failures.compareAndSet(null, x) } }, threadName)
            t.start()
            t
        }
        def fileA = new File(gitdir, 'a-xyz.xml')
        def fileB = new File(gitdir, 'b-xyz.xml')
        def fileC = new File(gitdir, 'c-xyz.xml')
        fileA.text = 'rev1'
        def a1 = ref('a', 1); def b2 = ref('b', 2); def c3 = ref('c', 3); def a4 = ref('a', 4)
        def h2 = run('p2', move(a1, b2), b2)
        def h3 = run('p3', move(b2, c3), c3)
        assert entered.p2.await(30, java.util.concurrent.TimeUnit.SECONDS)
        assert entered.p3.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "revision 4 finishes, then 2, then 3"
        plugin.jobChanged(move(c3, a4), a4)
        release.p2.countDown()
        h2.join(30000)
        release.p3.countDown()
        h3.join(30000)

        then: "the newest export at A survives; B and C are obsolete and gone"
        !h2.alive
        !h3.alive
        failures.get() == null
        fileA.text == 'rev4'
        !fileB.exists()
        !fileC.exists()
    }

    def "deleting many jobs retains no deletion records when no older writer is running"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        when:
        50.times { int n ->
            def jobref = Stub(JobScmReference) {
                getJobName() >> "job${n}".toString()
                getGroupPath() >> ''
                getId() >> "id${n}".toString()
                getVersion() >> 1
            }
            JobChangeEvent event = Stub(JobChangeEvent) {
                getOriginalJobReference() >> jobref
                getJobReference() >> jobref
                getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
            }
            plugin.jobChanged(event, jobref)
        }

        then:
        plugin.deletionRecordCount() == 0
    }

    def "a job change handler that began before a DELETE does not recreate the file after the DELETE finishes"() {
        given: "a MODIFY handler paused in its first file lookup, before it reaches serialize()"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'stale-handler') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent modify = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def localfile = new File(gitdir, 'blah-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def handler = new Thread({
            try { plugin.jobChanged(modify, jobref) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-handler')
        handler.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted completely, then the stale handler resumes"
        plugin.jobChanged(delete, jobref)
        proceed.countDown()
        handler.join(30000)

        then:
        !handler.alive
        failures.get() == null
        !localfile.exists()
        plugin.deletionRecordCount() == 0
    }

    def "a rename removes the old job file under the file lock, so a paused old-path writer cannot restore it"() {
        given: "a writer for the old path paused inside its serializer"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def entered = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        def slow = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args ->
                entered.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                args[1].write('old'.bytes)
            }
        }
        def fast = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('new'.bytes) }
        }
        def oldref = Stub(JobScmReference) {
            getJobName() >> 'old'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> slow
        }
        def newref = Stub(JobScmReference) {
            getJobName() >> 'new'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 2
            getJobSerializer() >> fast
        }
        JobChangeEvent rename = Stub(JobChangeEvent) {
            getOriginalJobReference() >> oldref
            getJobReference() >> newref
            getEventType() >> JobChangeEvent.JobChangeEventType.MODIFY_RENAME
        }
        def oldfile = new File(gitdir, 'old-xyz.xml')
        def newfile = new File(gitdir, 'new-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def writer = Thread.start {
            try { plugin.serialize(oldref, 'xml', true, false) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }
        assert entered.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the rename runs while that write is in progress, then the write finishes"
        def renamer = Thread.start {
            try { plugin.jobChanged(rename, newref) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }
        //bounded wait: unlocked, the rename removes the (not yet written) old file here; locked, it blocks
        renamer.join(500)
        release.countDown()
        writer.join(30000)
        renamer.join(30000)

        then: "only the new path remains"
        !writer.alive
        !renamer.alive
        failures.get() == null
        !oldfile.exists()
        newfile.exists()
    }

    def "a status request that began before a DELETE does not recreate the file or re-cache the job once the DELETE has finished"() {
        given: "a status request paused in its outer path lookup, before the refresh installs its marker"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j -> real.fileForJob(j) },
                pathForJob: { r ->
                    if (Thread.currentThread().name == 'stale-status') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.pathForJob(r)
                }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobref = Stub(JobScmReference) {
            getJobName() >> 'blah'
            getGroupPath() >> ''
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobref
            getJobReference() >> jobref
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def localfile = new File(gitdir, 'blah-xyz.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def requester = new Thread({
            try { plugin.getJobStatus(jobref) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'stale-status')
        requester.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the job is deleted completely, then the stale request resumes"
        plugin.jobChanged(delete, jobref)
        proceed.countDown()
        requester.join(30000)

        then:
        !requester.alive
        failures.get() == null
        !localfile.exists()
        plugin.jobStateMap['xyz'] == null
        plugin.deletionRecordCount() == 0
    }

    def "a batch status refresh does not recreate a job deleted while an earlier job was refreshing"() {
        given: "two jobs; the first one's refresh is paused while the second is deleted"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j -> real.fileForJob(j) },
                pathForJob: { r ->
                    if (Thread.currentThread().name == 'batch' && r.id == 'aaa') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.pathForJob(r)
                }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobA = Stub(JobScmReference) {
            getJobName() >> 'first'
            getGroupPath() >> ''
            getId() >> 'aaa'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobB
            getJobReference() >> jobB
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def fileB = new File(gitdir, 'second-bbb.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def batch = new Thread({
            try { plugin.refreshJobsStatus([jobA, jobB]) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'batch')
        batch.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the second job is deleted completely, then the batch resumes"
        plugin.jobChanged(delete, jobB)
        proceed.countDown()
        batch.join(30000)

        then: "the batch does not bring the deleted job back"
        !batch.alive
        failures.get() == null
        !fileB.exists()
        plugin.jobStateMap['bbb'] == null
    }

    def "serializing a batch does not recreate a job deleted while an earlier job was serializing"() {
        given: "two jobs; the first one's serialization is paused while the second is deleted"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j ->
                    if (Thread.currentThread().name == 'batch' && j.id == 'aaa') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.fileForJob(j)
                },
                pathForJob: { r -> real.pathForJob(r) }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobA = Stub(JobScmReference) {
            getJobName() >> 'first'
            getGroupPath() >> ''
            getId() >> 'aaa'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobB
            getJobReference() >> jobB
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def fileB = new File(gitdir, 'second-bbb.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def batch = new Thread({
            try { plugin.serializeAll(new LinkedHashSet([jobA, jobB]), 'xml', false, false) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'batch')
        batch.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the second job is deleted completely, then the batch resumes"
        plugin.jobChanged(delete, jobB)
        proceed.countDown()
        batch.join(30000)

        then: "the batch does not bring the deleted job back"
        !batch.alive
        failures.get() == null
        !fileB.exists()
    }

    def "a bulk status load does not restore the placeholder of a job deleted while init was constructing it"() {
        given: "a bulk load whose init is paused while building the second job's placeholder"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j -> real.fileForJob(j) },
                pathForJob: { r ->
                    if (Thread.currentThread().name == 'batch' && r.id == 'aaa') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.pathForJob(r)
                }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobA = Stub(JobScmReference) {
            getJobName() >> 'first'
            getGroupPath() >> ''
            getId() >> 'aaa'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobB
            getJobReference() >> jobB
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def fileB = new File(gitdir, 'second-bbb.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def jobs = [jobA, jobB]
        def initing = new java.util.concurrent.CountDownLatch(1)
        def go = new java.util.concurrent.CountDownLatch(1)
        def slowB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> { if (Thread.currentThread().name == 'batch') { initing.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS) }; 1 }
            getJobSerializer() >> serializer
        }
        def slowJobs = [jobA, slowB]
        def init = new Thread({
            try { plugin.initJobsStatus(slowJobs) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'batch')
        init.start()
        assert initing.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the second job is deleted while its placeholder is being built, then init resumes and the refresh runs"
        plugin.jobChanged(delete, jobB)
        go.countDown()
        init.join(30000)
        plugin.refreshJobsStatus(slowJobs)

        then: "no placeholder or file for the deleted job remains"
        !init.alive
        failures.get() == null
        plugin.jobStateMap['bbb'] == null
        !fileB.exists()
        plugin.deletionRecordCount() == 0
    }

    def "a bulk status load does not recreate a job deleted between init and its refresh"() {
        given: "a bulk load whose init has run"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j -> real.fileForJob(j) },
                pathForJob: { r ->
                    if (Thread.currentThread().name == 'batch' && r.id == 'aaa') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.pathForJob(r)
                }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobA = Stub(JobScmReference) {
            getJobName() >> 'first'
            getGroupPath() >> ''
            getId() >> 'aaa'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobB
            getJobReference() >> jobB
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def fileB = new File(gitdir, 'second-bbb.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def jobs = [jobA, jobB]
        plugin.initJobsStatus(jobs)

        when: "the second job is deleted completely before the matching refresh"
        plugin.jobChanged(delete, jobB)
        plugin.refreshJobsStatus(jobs)

        then: "the refresh does not bring it back and no deletion record is left behind"
        !fileB.exists()
        plugin.jobStateMap['bbb'] == null
        plugin.deletionRecordCount() == 0
    }

    def "a cache clean does not recreate a job deleted while an earlier job was being looked up"() {
        given: "two jobs; the first one's refresh is paused while the second is deleted"
        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        Export config = createTestConfig(gitdir, origindir)
        createGit(origindir).close()
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))

        def resolving = new java.util.concurrent.CountDownLatch(1)
        def proceed = new java.util.concurrent.CountDownLatch(1)
        def real = plugin.mapper
        plugin.mapper = [
                fileForJob: { j -> real.fileForJob(j) },
                pathForJob: { r ->
                    if (Thread.currentThread().name == 'batch' && r.id == 'aaa') {
                        resolving.countDown()
                        proceed.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    real.pathForJob(r)
                }
        ] as JobFileMapper
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        def jobA = Stub(JobScmReference) {
            getJobName() >> 'first'
            getGroupPath() >> ''
            getId() >> 'aaa'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        def jobB = Stub(JobScmReference) {
            getJobName() >> 'second'
            getGroupPath() >> ''
            getId() >> 'bbb'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
        JobChangeEvent delete = Stub(JobChangeEvent) {
            getOriginalJobReference() >> jobB
            getJobReference() >> jobB
            getEventType() >> JobChangeEvent.JobChangeEventType.DELETE
        }
        def fileB = new File(gitdir, 'second-bbb.xml')
        def failures = new java.util.concurrent.atomic.AtomicReference<Throwable>()
        def batch = new Thread({
            try { plugin.cleanJobStatusCache([jobA, jobB] as Set) } catch (Throwable t) { failures.compareAndSet(null, t) }
        }, 'batch')
        batch.start()
        assert resolving.await(30, java.util.concurrent.TimeUnit.SECONDS)

        when: "the second job is deleted completely, then the batch resumes"
        plugin.jobChanged(delete, jobB)
        proceed.countDown()
        batch.join(30000)

        then: "the batch does not bring the deleted job back"
        !batch.alive
        failures.get() == null
        !fileB.exists()
        plugin.jobStateMap['bbb'] == null
    }
}
