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

import com.dtolabs.rundeck.core.storage.ResourceMeta
import com.dtolabs.rundeck.core.storage.ResourceMetaBuilder
import com.dtolabs.rundeck.core.storage.StorageTree
import com.dtolabs.rundeck.core.storage.StorageTreeImpl
import com.dtolabs.rundeck.plugins.scm.JobExportReference
import com.dtolabs.rundeck.plugins.scm.JobFileMapper
import com.dtolabs.rundeck.plugins.scm.JobScmReference
import com.dtolabs.rundeck.plugins.scm.JobSerializer
import com.dtolabs.rundeck.core.common.PropertyRetriever
import com.dtolabs.rundeck.plugins.scm.ScmOperationContext
import com.dtolabs.rundeck.plugins.scm.ScmPluginException
import com.dtolabs.rundeck.plugins.scm.ScmUserInfo
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.GitCommand
import org.eclipse.jgit.api.TransportCommand
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.errors.NotSupportedException
import org.eclipse.jgit.errors.TransportException
import org.eclipse.jgit.lib.BaseRepositoryBuilder
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.transport.FetchConnection
import org.eclipse.jgit.transport.ssh.jsch.OpenSshConfig
import org.eclipse.jgit.transport.PushConnection
import org.eclipse.jgit.transport.SshSessionFactory
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.util.FileUtils
import org.eclipse.jgit.util.SystemReader
import org.rundeck.plugin.scm.git.config.Common
import org.rundeck.plugin.scm.git.config.Export
import spock.lang.Specification
import spock.lang.Unroll

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * Created by greg on 10/14/15.
 */
class BaseGitPluginSpec extends Specification {
    File tempdir

    def setup() {
        tempdir = File.createTempFile("BaseGitPluginSpec", "-test")
        tempdir.delete()
        SystemReader.setInstance(new TestSystemReader())
    }

    def cleanup() {
        System.clearProperty(GitScmSecurityConfig.ALLOWED_SCHEMES)
        System.clearProperty(GitScmSecurityConfig.BLOCK_INTERNAL)
        if (tempdir.exists()) {
            FileUtils.delete(tempdir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)
        }
    }
    def "getSshConfig"() {
        given:
        Common config = new Common(configInput)
        def base = new BaseGitPlugin(config)
        when:
        def sshConfig = base.sshConfig

        then:
        sshConfig == sshResult

        where:
        sshResult                      | configInput
        [:]                            | [:]
        [StrictHostKeyChecking: 'yes'] | [strictHostKeyChecking: 'yes']
        [StrictHostKeyChecking: 'no']  | [strictHostKeyChecking: 'no']
        [:]                            | [strictHostKeyChecking: 'ask']
        [:]                            | [strictHostKeyChecking: 'other']
    }

    def "workdirCheckedOutOn is true only for existing checkout of that branch"() {
        given:
        def gitdir = new File(tempdir, 'scm')
        def git = Git.init().setDirectory(gitdir).call()
        new File(gitdir, 'readme.txt') << 'hi'
        git.add().addFilepattern('readme.txt').call()
        git.commit().setMessage('init').setCommitter('test', 'test@example.com').call()
        git.close()
        def plugin = new BaseGitPlugin(new Common())

        expect:
        plugin.workdirCheckedOutOn(gitdir, 'master')
        !plugin.workdirCheckedOutOn(gitdir, 'dev2')
        !plugin.workdirCheckedOutOn(new File(tempdir, 'missing'), 'master')
    }

    def "createBranch leaves HEAD on the base branch when the push fails"() {
        given: "a workdir cloned from a remote that is then made unreachable"
        def origindir = new File(tempdir, 'origin')
        def gitdir = new File(tempdir, 'scm')
        def origin = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, origin, 'testcommit.txt', 'blah')
        origin.close()

        def git = Git.cloneRepository()
                .setURI(origindir.absolutePath)
                .setDirectory(gitdir)
                .setBranch('master')
                .call()
        def repoConfig = git.repository.config
        repoConfig.setString('remote', 'origin', 'url', new File(tempdir, 'gone').absolutePath)
        repoConfig.save()

        def plugin = new BaseGitPlugin(new Common())
        plugin.git = git
        plugin.branch = 'dev2'
        def context = Mock(ScmOperationContext)

        when: "the export branch is created but cannot be pushed"
        plugin.createBranch(context, 'dev2', 'master')

        then: "the failure surfaces and HEAD stays on the base branch, so the next initialize retries instead of passing silently"
        thrown(ScmPluginException)
        git.repository.getFullBranch() == 'refs/heads/master'

        cleanup:
        git.close()
    }

    def "cloneOrCreate leaves git/repo null, not a closed reference, when a re-clone fails"() {
        given: "a workdir whose configured remote url differs from the requested one, forcing a re-clone"
        def origindir = new File(tempdir, 'origin')
        def gitdir = new File(tempdir, 'scm')
        def origin = GitExportPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, origin, 'testcommit.txt', 'blah')
        origin.close()

        def git = Git.cloneRepository()
                .setURI(origindir.absolutePath)
                .setDirectory(gitdir)
                .setBranch('master')
                .call()

        def plugin = new BaseGitPlugin(new Common())
        plugin.branch = 'master'
        //simulate an already-initialized plugin pointing at the old (about to be replaced) repo
        plugin.git = git
        plugin.repo = git.repository
        def context = Mock(ScmOperationContext)

        when: "cloneOrCreate re-clones from a different, unreachable url and the clone fails"
        plugin.cloneOrCreate(context, gitdir, new File(tempdir, 'gone').absolutePath, 'export')

        then: "the failure surfaces, and git/repo are null rather than left pointing at a closed repository"
        thrown(ScmPluginException)
        plugin.git == null
        plugin.repo == null
    }

    @Unroll
    def "serialize job to valid file path"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobScmReference) {
            getVersion()>>1L
            getSourceId() >> sourceId
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()

        when:
        base.serialize(job, format, !stripUuid, useSourceId)

        then:
        1 * base.mapper.fileForJob(_) >> outfile
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(format, !null, (!stripUuid), sourceId) >> { args ->
                args[1].write('data'.bytes)
            }
        }
        outfile.text=='data'


        where:
        format | stripUuid | useSourceId | sourceId
        'xml'  | true      | false       | null
        'xml'  | true      | true        | null
        'xml'  | true      | true        | '123'
        'yaml' | true      | false       | null
        'yaml' | true      | true        | null
        'yaml' | true      | true        | '123'
        'xml'  | false     | false       | null
        'xml'  | false     | true        | null
        'xml'  | false     | true        | '123'
        'yaml' | false     | false       | null
        'yaml' | false     | true        | null
        'yaml' | false     | true        | '123'
    }

    /**
     * Groovy 5 gives File an asBoolean() based on existence, so a null-check written as
     * {@code !outfile} is also true for a non-null File that does not exist yet -- the normal
     * case when a job is first created. These cover both ways a not-yet-existing file reaches
     * serialize().
     */
    def "serialize job to a file path that does not exist yet creates it"() {
        given:
        def base = new BaseGitPlugin(new Common())
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobScmReference) { getVersion() >> 1L }
        def outfile = new File(tempdir, 'new/dir/job.xml')
        assert !outfile.exists()

        when:
        base.serialize(job, 'xml', true, false)

        then: "path resolved by the mapper, parent dirs created, content written"
        1 * base.mapper.fileForJob(_) >> outfile
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize('xml', _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        outfile.text == 'data'
    }

    def "serialize job honors an explicit outfile that does not exist yet"() {
        given:
        def base = new BaseGitPlugin(new Common())
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobScmReference) { getVersion() >> 1L }
        def outfile = new File(tempdir, 'explicit/job.xml')
        assert !outfile.exists()

        when:
        base.serialize(job, 'xml', true, false, outfile)

        then: "a non-null outfile is used as given, never replaced by the mapper's path"
        0 * base.mapper.fileForJob(_)
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize('xml', _, _, _) >> { args -> args[1].write('data'.bytes) }
        }
        outfile.text == 'data'
    }

    def "serialize job with two threads will not write same revision twice"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }
        def job2 = Mock(JobExportReference){
            getVersion()>>1L
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()

        AtomicLong counter = new AtomicLong(-1)
        base.fileSerializeRevisionCounter[outfile]=counter
        AtomicLong serializedCounter=new AtomicLong(0)

        _ * job.getJobSerializer() >> Mock(JobSerializer) {
            _ * serialize(format, !null, _,_) >> { args ->
                serializedCounter.incrementAndGet()
                args[1].write('data'.bytes)
            }
        }
        _ * job2.getJobSerializer() >> Mock(JobSerializer) {
            _ * serialize(format, !null, _,_) >> { args ->
                serializedCounter.incrementAndGet()
                args[1].write('data2'.bytes)
            }
        }
        when:
        def latch = new CountDownLatch(2)
        synchronized (counter){
            //grab lock on counter
            //now start threads which will block at the synchronized block
            def t1=Thread.start {
                base.serialize(job, format, true, false)
                latch.countDown()
            }
            def t2=Thread.start {
                base.serialize(job2, format, true, false)
                latch.countDown()
            }
        }
        //wait until they are done
        latch.await()

        then:
        2 * base.mapper.fileForJob(_) >> outfile

        1L == serializedCounter.longValue()


        where:
        format | _
        'xml'  | _
        'yaml' | _
    }
    def "serialize job with two revision will not write older revision"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }
        def newerJob = Mock(JobExportReference){
            getVersion()>>2L
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()

        AtomicLong counter = new AtomicLong(-1)
        base.fileSerializeRevisionCounter[outfile]=counter
        AtomicLong serializedCounter=new AtomicLong(0)

        _ * job.getJobSerializer() >> Mock(JobSerializer) {
            0 * serialize(format, !null, _,_) >> { args ->
                serializedCounter.incrementAndGet()
                args[1].write('data'.bytes)
            }
        }
        _ * newerJob.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(format, !null, _,_) >> { args ->
                serializedCounter.incrementAndGet()
                args[1].write('data2'.bytes)
            }
        }
        when:

        base.serialize(newerJob, format, true, false)

        base.serialize(job, format, true, false)

        then:
        2 * base.mapper.fileForJob(_) >> outfile

        1L == serializedCounter.longValue()


        where:
        format | _
        'xml'  | _
        'yaml' | _
    }

    def "serialize job: cannot create parent dir"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }
        def outfile1 = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile1.deleteOnExit()

        //parent dir is actually a file, so mkdirs() will fail
        def outfile = new File(outfile1, "test")


        when:
        base.serialize(job, format, true, false)

        then:
        1 * base.mapper.fileForJob(_) >> outfile
        ScmPluginException e = thrown()
        e.message.startsWith('Cannot create necessary dirs to serialize file to path')

        where:
        format | _
        'xml'  | _
        'yaml' | _
    }

    def "serialize job: no output"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()

        when:
        base.serialize(job, format, true, false)

        then:
        1 * base.mapper.fileForJob(_) >> outfile
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(format, !null, _,_)//no write to stream
        }
        ScmPluginException e = thrown()
        e.message.startsWith('Failed to serialize job, no content was written')

        where:
        format | _
        'xml'  | _
        'yaml' | _
    }

    def "serialize job: IO exception"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()

        when:
        base.serialize(job, format, true, false)

        then:
        1 * base.mapper.fileForJob(_) >> outfile
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(format, !null, _,_) >> {
                throw new IOException("test forced error")
            }
        }
        ScmPluginException e = thrown()
        e.message.startsWith('Failed to serialize job')
        e.message.endsWith('test forced error')

        where:
        format | _
        'xml'  | _
        'yaml' | _
    }


    def "serialize temp"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference){
            getVersion()>>1L
        }

        when:
        def outfile = base.serializeTemp(job, format, true, false)


        then:
        1 * job.getJobSerializer() >> Mock(JobSerializer) {
            1 * serialize(format, !null, _,_)
        }
        outfile != null
        outfile.isFile()


        where:
        format | _
        'xml'  | _
        'yaml' | _
    }

    def "serialize and serializeTemp do not register a deleteOnExit hook for their temp files"() {
        given: "deleteOnExit() permanently roots a file's name in the static, JVM-wide" +
                " DeleteOnExitHook set, which is never pruned - both methods must delete their" +
                " temp files directly (serialize() in a finally block, serializeTemp() on failure" +
                " and via the caller once done with the file it returns) instead of relying on it"
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.mapper = Mock(JobFileMapper)
        def job = Mock(JobExportReference) {
            getVersion() >> 1L
            getJobSerializer() >> Mock(JobSerializer) {
                serialize(_, _, _, _) >> { args -> args[1].write('data'.bytes) }
            }
        }
        def outfile = File.createTempFile("BaseGitPluginSpec", "serialize-job.temp")
        outfile.deleteOnExit()
        base.mapper.fileForJob(_) >> outfile

        int deleteOnExitCalls = 0
        def originalDeleteOnExit = File.metaClass.getMetaMethod('deleteOnExit')
        File.metaClass.deleteOnExit = { ->
            deleteOnExitCalls++
            originalDeleteOnExit.invoke(delegate)
        }

        when:
        base.serialize(job, 'xml', true, false)
        def tempResult = base.serializeTemp(job, 'xml', true, false)

        then:
        deleteOnExitCalls == 0

        cleanup:
        GroovySystem.metaClassRegistry.removeMetaClass(File)
        tempResult?.delete()
    }

    def "fetch from remote clean"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)

        def gitdir = new File(tempdir, 'scm')
        def origindir = new File(tempdir, 'origin')
        //create a git dir
        createGit(origindir).close()
        def git = Git.cloneRepository().
                setRemote("origin").
                setBranch("master").
                setURI(origindir.absolutePath).
                setDirectory(gitdir).
                call()

        base.git = git

        when:
        def update = base.fetchFromRemote(Mock(ScmOperationContext))

        then:
        update == null
    }

    def "fetch from remote with changes"() {
        given:
        Common config = new Common()
        def base = new BaseGitPlugin(config)
        base.branch = 'master'

        def gitdir = new File(tempdir, 'scm')
        gitdir.mkdir()
        def origindir = new File(tempdir, 'origin')
        createGit(origindir).close()
        def remotegit = Git.open(origindir)
        def commit1 = GitExportPluginSpec.addCommitFile(origindir, remotegit, 'afile', 'blah')
        remotegit.close()

        //clone a git dir
        def git = Git.cloneRepository().
                setRemote("origin").
                setBranch("master").
                setURI(origindir.absolutePath).
                setDirectory(gitdir).
                call()

        base.git = git

        remotegit = Git.open(origindir)
        def commit = GitExportPluginSpec.addCommitFile(origindir, remotegit, 'afile', 'blah2')
        remotegit.close()

        when:
        def update = base.fetchFromRemote(Mock(ScmOperationContext))

        then:
        commit1 != null
        commit != null
        git != null
        git.repository.config.getString('branch', 'master', 'remote') == 'origin'
        base.remoteTrackingBranch(git) == 'refs/remotes/origin/master'
        update != null
        update.remoteName == 'refs/heads/master'
        update.localName == 'refs/remotes/origin/master'
        update.oldObjectId == commit1
        update.newObjectId == commit
        0 * base.git.getRepository().close()
        0 * base.git.close()
    }


    static void setRemote(Git git, String remote, String url) {
        git.repository.config.setString("remote", remote, "url", url)
        git.repository.config.save()
    }

    static Git createGit(final File file) {
        Git.init().setDirectory(file).call()
    }


    def "expand user string"() {
        given:
        def userinfo = Stub(ScmUserInfo) {
            getUserName() >> 'Z'
            getFirstName() >> 'A'
            getLastName() >> 'B'
            getFullName() >> 'A B'
            getEmail() >> 'c@d.e'
        }

        expect:
        BaseGitPlugin.expand(input, userinfo) == result

        where:
        input                                                                           | result
        'Blah'                                                                          | 'Blah'
        '${user.userName}'                                                              | 'Z'
        '${user.login}'                                                                 | 'Z'
        '${user.fullName}'                                                              | 'A B'
        '${user.firstName}'                                                             | 'A'
        '${user.lastName}'                                                              | 'B'
        '${user.email}'                                                                 | 'c@d.e'
        'Bob ${user.firstName} x ${user.lastName} y ${user.email} H ${user.userName} I' | 'Bob A x B y c@d.e H Z I'
    }

    def "expand context vars in path"() {
        given:
        def userinfo = Stub(ScmUserInfo) {
            getUserName() >> 'Z'
            getFirstName() >> 'A'
            getLastName() >> 'B'
            getFullName() >> 'A B'
            getEmail() >> 'c@d.e'
        }
        def context = Stub(ScmOperationContext) {
            getUserInfo() >> userinfo
            getFrameworkProject() >> 'testproject'
        }

        expect:
        BaseGitPlugin.expandContextVarsInPath(context, path) == result

        where:
        path                           | result
        'a/b/c'                        | 'a/b/c'
        'a/${user.login}/c'            | 'a/Z/c'
        'a/${user.userName}/c'         | 'a/Z/c'
        'a/${user.firstName}/c'        | 'a/A/c'
        'a/${user.lastName}/c'         | 'a/B/c'
        'a/${user.fullName}/c'         | 'a/A B/c'
        'a/${user.email}/c'            | 'a/c@d.e/c'
        'a/${project}/c'               | 'a/testproject/c'
        'a/${project}/${user.login}/c' | 'a/testproject/Z/c'
    }

    def "expand user missing info"() {
        given:
        def userinfo = Stub(ScmUserInfo) {
        }

        expect:
        BaseGitPlugin.expand(input, userinfo) == result

        where:
        input                                                                           | result
        'Blah'                                                                          | 'Blah'
        '${user.userName}'                                                              | ''
        '${user.fullName}'                                                              | ''
        '${user.firstName}'                                                             | ''
        '${user.lastName}'                                                              | ''
        '${user.email}'                                                                 | ''
        'Bob ${user.firstName} x ${user.lastName} y ${user.email} H ${user.userName} I' | 'Bob  x  y  H  I'
    }

    def "ensure StrictHostKeyChecking config is applied for username/password git repo"() {
        when:
        Common initCfg = new Common()
        initCfg.gitPasswordPath = "keys/scm/pwd"
        initCfg.rawInput = [:]
        BaseGitPlugin git = new BaseGitPlugin(initCfg)
        def resourceMeta = Mock(ResourceMeta)
        def mockResource = Mock(org.rundeck.storage.api.Resource) {
            getContents() >> resourceMeta
        }
        def mockTree = Mock(StorageTree) {
            hasResource(_) >> true
            getResource(_) >> mockResource
        }
        def userInfo = Mock(ScmUserInfo) {
            getUserName() >> "test"
        }
        def ctx = Mock(ScmOperationContext) {
            getUserInfo() >> userInfo
            getStorageTree() >> mockTree
        }

        def mockRepo = Mock(RepositoryMock)
        def command = new TransportCommandMock(mockRepo)
        def transport = new SshTransportMock(new URIish(url))
        def host = Mock(OpenSshHostMock)
        def session = Mock(com.jcraft.jsch.Session)
        git.setupTransportAuthentication(configMap,ctx,command,url)
        command.callback.configure(transport)
        transport.factory.configure(host,session)

        then:
            configMap.each { k, v ->
            session.getConfig(k) == v
        }


        where:
        url                       | configMap
        "test@host:/git/repo.git" | ["ConfigProp":"Value"]
        "test@host:/git/repo.git" | ["ConfigProp":"Value", "StrictHostKeyChecking":"true"]
    }

    def "user has access to the common config key or password or not"(){
        given:
        def username = 'user'
        def userStorageTree = Mock(StorageTreeImpl){
            hasPath(validPathForUser) >> true
        }
        def context = Mock(ScmOperationContext){
            getStorageTree() >> userStorageTree
            getUserInfo() >> Mock(ScmUserInfo){
                getUserName() >> username
            }
        }
        def commonConfig = Mock(Common){
            getGitPasswordPath() >> commonConfigPassword
            getSshPrivateKeyPath() >> commonConfigKey
        }
        def baseGitPlugin = new BaseGitPlugin(commonConfig)

        when:
        def userHasAccess = baseGitPlugin.userHasAccessToCommonConfigKeyOrPassword(context)

        then:
        methodResult == userHasAccess

        where:
        validPathForUser      | commonConfigPassword    | commonConfigKey         | methodResult
        'keys/grantedAccess'  | 'keys/grantedAccess'    | null                    | true
        'keys/grantedAccess'  | null                    | 'keys/grantedAccess'    | true
        'keys/grantedAccess'  | null                    | null                    | true
        'keys/grantedAccess'  | null                    | 'keys/notGrantedAccess' | false
        'keys/grantedAccess'  | 'keys/notGrantedAccess' | null                    | false

    }

    private static Map placeholder(Map content) {
        def marker = new BaseGitPlugin.RefreshPlaceholder()
        marker.putAll(content)
        marker
    }

    def "RefreshPlaceholder uses identity, not content, for equals/hashCode"() {
        given: "two placeholders with identical content, as two concurrent refreshes of the same unchanged job would produce"
        def a = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        def b = placeholder([synch: 'LOADING', id: 'job1', version: 1])

        // invoked reflectively, since Groovy's dynamic dispatch for a directly-compiled a.equals(b)
        // (or a == b) routes through its own structural comparison for Map operands regardless of
        // an overridden equals() - see the javadoc on RefreshPlaceholder. The real call sites in
        // production code go through java.util.Map's plain-Java default replace/remove methods,
        // which dispatch equals() normally and are unaffected; this reflective call exercises the
        // same normal JVM dispatch to verify the override itself is correct.
        def equalsMethod = a.getClass().getMethod("equals", Object)

        expect: "they are never equal to each other, only to themselves"
        !(equalsMethod.invoke(a, b) as boolean)
        equalsMethod.invoke(a, a) as boolean
    }

    def "publishJobStatusIfCurrent drops a stale result regardless of which refresh finishes first"() {
        given: "two overlapping refreshes for the same (unchanged) job - content-identical placeholders"
        def plugin = new BaseGitPlugin(new Common())
        def olderPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        def newerPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        plugin.beginJobStatusRefresh('job1', olderPlaceholder)
        plugin.beginJobStatusRefresh('job1', newerPlaceholder)

        when: "the older, slower refresh finishes last and tries to publish"
        def staleResult = [synch: 'CLEAN', id: 'job1', version: 1, ident: 'stale']
        plugin.publishJobStatusIfCurrent('job1', olderPlaceholder, staleResult)

        then: "its result is dropped: the newer refresh's placeholder is still in place, untouched"
        plugin.jobStateMap['job1'].is(newerPlaceholder)

        when: "the newer refresh then finishes and publishes"
        def freshResult = [synch: 'CLEAN', id: 'job1', version: 1, ident: 'fresh']
        plugin.publishJobStatusIfCurrent('job1', newerPlaceholder, freshResult)

        then: "its result is accepted"
        plugin.jobStateMap['job1'].is(freshResult)
    }

    def "publishJobStatusIfCurrent rejects an older refresh even if it happens to finish first"() {
        given: "the same overlapping scenario, but the older refresh finishes (and publishes) before the newer one"
        def plugin = new BaseGitPlugin(new Common())
        def olderPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        def newerPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        plugin.beginJobStatusRefresh('job1', olderPlaceholder)
        plugin.beginJobStatusRefresh('job1', newerPlaceholder)

        when: "the older refresh finishes first and publishes"
        plugin.publishJobStatusIfCurrent('job1', olderPlaceholder, [synch: 'CLEAN', id: 'job1', ident: 'stale'])

        then: "its result is dropped: it is no longer the currently-installed placeholder"
        plugin.jobStateMap['job1'].is(newerPlaceholder)

        when: "the newer refresh then finishes and publishes"
        def freshResult = [synch: 'CLEAN', id: 'job1', ident: 'fresh']
        plugin.publishJobStatusIfCurrent('job1', newerPlaceholder, freshResult)

        then: "its (truly current) result is accepted, not blocked by the earlier publish attempt"
        plugin.jobStateMap['job1'].is(freshResult)
    }

    def "abandonJobStatusRefresh only clears its own placeholder, never a newer refresh's"() {
        given: "two overlapping refreshes for the same job"
        def plugin = new BaseGitPlugin(new Common())
        def olderPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        def newerPlaceholder = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        plugin.beginJobStatusRefresh('job1', olderPlaceholder)
        plugin.beginJobStatusRefresh('job1', newerPlaceholder)

        when: "the older refresh fails and abandons its own placeholder"
        plugin.abandonJobStatusRefresh('job1', olderPlaceholder)

        then: "the newer refresh's placeholder is untouched, not left stuck or wiped"
        plugin.jobStateMap['job1'].is(newerPlaceholder)
    }

    def "a deletion's unconditional removal can't be resurrected by an in-flight refresh"() {
        given: "a refresh in progress for a job that then gets deleted out from under it"
        def plugin = new BaseGitPlugin(new Common())
        def loadingMarker = placeholder([synch: 'LOADING', id: 'job1', version: 1])
        plugin.beginJobStatusRefresh('job1', loadingMarker)

        when: "the job is deleted (an unconditional removal, as done on a real DELETE event)"
        plugin.jobStateMap.remove('job1')

        and: "the in-flight refresh finishes afterward and tries to publish"
        plugin.publishJobStatusIfCurrent('job1', loadingMarker, [synch: 'CLEAN', id: 'job1'])

        then: "the job stays forgotten - its stale result isn't resurrected"
        !plugin.jobStateMap.containsKey('job1')
    }

    def "local path is rejected when the scheme allowlist excludes file"() {
        given:
        System.setProperty(GitScmSecurityConfig.ALLOWED_SCHEMES, 'https,http,ssh')
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        def command = new TransportCommandMock(Mock(RepositoryMock))

        when:
        plugin.setupTransportAuthentication([:], Mock(ScmOperationContext), command, '/tmp/repo.git')

        then:
        def error = thrown(ScmPluginException)
        error.message == "Git URL scheme 'file' is not allowed."
    }

    def "https url is unchanged when no security properties are set"() {
        given:
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        def command = new TransportCommandMock(Mock(RepositoryMock))

        when:
        plugin.setupTransportAuthentication([:], Mock(ScmOperationContext), command, 'https://example.com/repo.git')

        then:
        notThrown(ScmPluginException)
        command.callback == null
    }

    def "loopback is rejected when blockInternalAddresses comes from the operation context"() {
        given:
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        def command = new TransportCommandMock(Mock(RepositoryMock))
        def context = Mock(ScmOperationContext) {
            getRuntimePropertyRetriever() >> new PropertyRetriever() {
                @Override
                String getProperty(String name) {
                    return name == GitScmSecurityConfig.BLOCK_INTERNAL ? 'true' : null
                }
            }
        }

        when:
        plugin.setupTransportAuthentication([:], context, command, 'https://127.0.0.1/repo.git')

        then:
        def error = thrown(ScmPluginException)
        error.message == InternalAddressGuard.HOST_NOT_ALLOWED
    }

    def "remote transport errors are not returned to the caller"() {
        given:
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        plugin.branch = 'main'
        def leaked = new org.eclipse.jgit.errors.TransportException('invalid advertisement of secret-line')

        when:
        def failure = plugin.remoteAccessFailure('Failed cloning the repository from http://127.0.0.1/repo.git', leaked)

        then:
        failure.message == GitTransportErrors.GENERIC_ACCESS_MESSAGE
        !failure.message.contains('secret-line')
    }

    def "failure wrappers leave no credential anywhere in the cause/suppressed graph when only a nested exception carries it"() {
        given: "a clean outer message wrapping a credential-bearing cause and suppressed exception"
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        plugin.branch = 'main'
        def error = new org.eclipse.jgit.errors.TransportException(
                'clean outer message',
                new IOException('fatal: https://user:secret@example.com/repo.git not found')
        )
        error.addSuppressed(new IOException('also https://user:secret@example.com/repo.git'))

        when:
        def failure = wrapper(plugin, error)

        then: "no throwable reachable from the result mentions the credential"
        def seen = Collections.newSetFromMap(new IdentityHashMap())
        def pending = [failure]
        while (pending) {
            Throwable t = pending.remove(0)
            if (!seen.add(t)) {
                continue
            }
            assert !String.valueOf(t.message).contains('secret')
            if (t.cause) {
                pending << t.cause
            }
            pending.addAll(t.suppressed)
        }

        where:
        wrapper << [
                { BaseGitPlugin p, Exception e -> p.remoteAccessFailure('Failed cloning', e) },
                { BaseGitPlugin p, Exception e -> p.localIoFailure('Failed saving config', e) },
        ]
    }

    def "remoteAccessFailure replaces a sensitive-transport error's cause with a redacted one and keeps its classification"() {
        given: "the exception's own message is already safe (GitTransportErrors' generic message)," +
                " but its cause must not leak the credential either - while causedBy() can still" +
                " classify it, since clusterFixJobs()/keepClusterPullFailure() classify a pull" +
                " failure by walking causedBy(e, JGitInternalException/GitAPIException) on this chain"
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        plugin.branch = 'main'
        def leaked = new org.eclipse.jgit.errors.TransportException(
                'fatal: repository https://user:secret@example.com/repo.git not found'
        )

        when:
        def failure = plugin.remoteAccessFailure('Failed cloning the repository', leaked)

        then:
        failure.message == GitTransportErrors.GENERIC_ACCESS_MESSAGE
        failure.cause != null
        !failure.cause.is(leaked)
        failure.cause.message.startsWith(leaked.class.name)
        !failure.cause.message.contains('secret')
        //the real failure site, not wherever the redaction itself happened to run
        failure.cause.stackTrace == leaked.stackTrace
        BaseGitPlugin.causedBy(failure, org.eclipse.jgit.errors.TransportException)
        BaseGitPlugin.causedBy(failure, org.eclipse.jgit.api.errors.GitAPIException) == false
    }

    def "remoteAccessFailure replaces a non-transport error's cause with a redacted one"() {
        given: "a failure GitTransportErrors doesn't replace (safe == null), so the exception's own" +
                " message is the redacted one built here - the cause must match it, rather than" +
                " carrying the raw text or being dropped entirely"
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        plugin.branch = 'main'
        def leaked = new Exception('fatal: repository https://user:secret@example.com/repo.git not found')

        when:
        def failure = plugin.remoteAccessFailure('Failed cloning the repository', leaked)

        then:
        !failure.message.contains('secret')
        failure.cause != null
        !failure.cause.is(leaked)
        !failure.cause.message.contains('secret')
        failure.cause.stackTrace == leaked.stackTrace
    }

    def "remoteAccessFailure redacts the cause whatever its type, with no constructor needed"() {
        given: "an exception type with no (String) constructor: the redacted cause does not depend on" +
                " rebuilding the original, so it is still replaced and never the credential-bearing original"
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        plugin.branch = 'main'
        def leaked = new NoStringCtorException()

        when:
        def failure = plugin.remoteAccessFailure('Failed cloning the repository', leaked)

        then:
        !failure.message.contains('secret')
        failure.cause != null
        !failure.cause.is(leaked)
        !failure.cause.message.contains('secret')
    }

    def "a clone whose config.save() fails closes the repository, clears state and keeps the I/O error"() {
        given: "a real local origin, and a plugin whose clone succeeds but whose .git/config cannot be locked"
        File origin = File.createTempDir('origin-', '')
        File base = File.createTempDir('base-', '')
        base.deleteDir()
        def seed = Git.init().setDirectory(origin).call()
        new File(origin, 'a.txt').text = 'a'
        seed.add().addFilepattern('a.txt').call()
        seed.commit().setMessage('init').setAuthor('t', 't@example.com').setCommitter('t', 't@example.com').call()
        String originBranch = seed.repository.branch
        seed.close()
        Repository cloned = null
        def plugin = new BaseGitPlugin(new Common(rawInput: [:])) {
            @Override
            protected Git runClone(org.eclipse.jgit.api.CloneCommand command) {
                def g = super.runClone(command)
                cloned = g.repository
                //a directory where JGit wants its lock file makes StoredConfig.save() throw IOException
                new File(base, '.git/config.lock').mkdir()
                return g
            }
        }
        plugin.branch = originBranch
        def context = Mock(ScmOperationContext) { getFrameworkProject() >> 'proj' }

        when:
        plugin.cloneOrCreate(context, base, origin.toURI().toString(), 'export')

        then:
        def e = thrown(ScmPluginException)
        e.message.startsWith('Failed configuring cloned repository')
        e.cause instanceof IOException
        plugin.git == null
        plugin.repo == null
        //Repository.close() ran: use count back to zero
        (Repository.getDeclaredField('useCnt').with { it.accessible = true; it.get(cloned) }).get() == 0

        cleanup:
        origin.deleteDir()
        base.deleteDir()
    }

    def "localIoFailure replaces the cause with a redacted one"() {
        given:
        def plugin = new BaseGitPlugin(new Common(rawInput: [:]))
        def leaked = new java.io.IOException('fatal: repository https://user:secret@example.com/repo.git not found')

        when:
        def failure = plugin.localIoFailure('Failed configuring cloned repository', leaked)

        then:
        !failure.message.contains('secret')
        failure.cause != null
        !failure.cause.is(leaked)
        !failure.cause.message.contains('secret')
        failure.cause.stackTrace == leaked.stackTrace
    }

    static class NoStringCtorException extends RuntimeException {
        NoStringCtorException() {
            super('fatal: repository https://user:secret@example.com/repo.git not found')
        }
    }

    //Signed Jar classes cannot be directly mocked. Hence.....
    static abstract class RepositoryMock extends Repository {
        protected RepositoryMock(final BaseRepositoryBuilder options) {
            super(options)
        }
    }
    static class TransportCommandMock extends TransportCommand {
        TransportConfigCallback callback
        protected TransportCommandMock(final Repository repo) {
            super(repo)
        }

        @Override
        Object call() throws GitAPIException {
            return null
        }

        @Override
        GitCommand setTransportConfigCallback(final TransportConfigCallback transportConfigCallback) {
            callback = transportConfigCallback
            return super.setTransportConfigCallback(transportConfigCallback)
        }
    }
    static class SshTransportMock extends SshTransport {
        SshSessionFactory factory

        protected SshTransportMock(final URIish uri) {
            super(uri)
        }

        @Override
        void setSshSessionFactory(final SshSessionFactory factory) {
            this.factory = factory
            super.setSshSessionFactory(factory)
        }

        @Override
        FetchConnection openFetch() throws NotSupportedException, TransportException {
            return null
        }

        @Override
        PushConnection openPush() throws NotSupportedException, TransportException {
            return null
        }
    }
    static class OpenSshHostMock extends OpenSshConfig.Host {

    }
}
