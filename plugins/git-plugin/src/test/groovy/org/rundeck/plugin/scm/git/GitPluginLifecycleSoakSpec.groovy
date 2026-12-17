package org.rundeck.plugin.scm.git

import com.dtolabs.rundeck.plugins.scm.JobScmReference
import com.dtolabs.rundeck.plugins.scm.JobSerializer
import com.dtolabs.rundeck.plugins.scm.ScmOperationContext
import com.sun.management.UnixOperatingSystemMXBean
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.util.FileUtils
import org.eclipse.jgit.util.SystemReader
import org.rundeck.plugin.scm.git.config.Export
import spock.lang.Specification

import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Bounded soak/concurrency checks for the plugin repository lifecycle (RUN-4881), run against a
 * local repository used as the remote. They assert that repeatedly creating, using and cleaning up
 * a plugin does not leak file descriptors, and that concurrent status reads do not fail or hang.
 * Real SSH remotes and multi-hour heap soaks cannot run in a unit test and stay manual validation.
 */
class GitPluginLifecycleSoakSpec extends Specification {
    File tempdir

    def setup() {
        tempdir = File.createTempFile("GitPluginLifecycleSoakSpec", "-test")
        tempdir.delete()
        SystemReader.setInstance(new TestSystemReader())
    }

    def cleanup() {
        if (tempdir.exists()) {
            FileUtils.delete(tempdir, FileUtils.RECURSIVE | FileUtils.IGNORE_ERRORS)
        }
    }

    private static long openFileDescriptors() {
        def os = ManagementFactory.operatingSystemMXBean
        return os instanceof UnixOperatingSystemMXBean ? ((UnixOperatingSystemMXBean) os).openFileDescriptorCount : -1L
    }

    private File originWithJob() {
        def origindir = new File(tempdir, 'origin')
        Git git = BaseGitPluginSpec.createGit(origindir)
        GitExportPluginSpec.addCommitFile(origindir, git, 'a/b/name-xyz.xml', 'blah')
        git.close()
        return origindir
    }

    private JobScmReference jobRef() {
        def serializer = Stub(JobSerializer) {
            serialize(_, _, _, _) >> { args -> args[1].write('blah'.bytes) }
        }
        return Stub(JobScmReference) {
            getJobName() >> 'name'
            getGroupPath() >> 'a/b'
            getId() >> 'xyz'
            getVersion() >> 1
            getJobSerializer() >> serializer
        }
    }

    def "repeated plugin initialize, status and cleanup does not leak file descriptors"() {
        given:
        def origindir = originWithJob()
        long before0 = openFileDescriptors()
        def runOnce = { int i ->
            Export config = GitExportPluginSpec.createTestConfig(new File(tempdir, "scm$i"), origindir)
            def plugin = new GitExportPlugin(config)
            plugin.initialize(Mock(ScmOperationContext))
            plugin.getStatus(Mock(ScmOperationContext))
            plugin.getJobStatus(jobRef())
            plugin.cleanup()
        }
        // warm up so one-time JVM/JGit descriptors are not counted as growth
        3.times { runOnce(100 + it) }
        long baseline = openFileDescriptors()

        when:
        40.times { runOnce(it) }
        long after = openFileDescriptors()

        then: "descriptors stay flat across 40 plugin lifecycles (allowing small background noise)"
        before0 < 0 || after - baseline <= 10
    }

    def "concurrent status reads against one plugin neither fail nor hang"() {
        given:
        def origindir = originWithJob()
        Export config = GitExportPluginSpec.createTestConfig(new File(tempdir, 'scm'), origindir)
        def plugin = new GitExportPlugin(config)
        plugin.initialize(Mock(ScmOperationContext))
        int threads = 8
        def pool = Executors.newFixedThreadPool(threads)
        def start = new CountDownLatch(1)
        def ref = jobRef()

        when:
        def futures = (0..<threads).collect { int t ->
            pool.submit({
                start.await()
                10.times {
                    if (t % 2 == 0) {
                        plugin.getJobStatus(ref)
                    } else {
                        plugin.getStatus(Mock(ScmOperationContext))
                    }
                }
                return true
            } as Callable<Boolean>)
        }
        start.countDown()
        def results = futures.collect { it.get(60, TimeUnit.SECONDS) }

        then:
        results.every { it }

        cleanup:
        pool.shutdownNow()
        plugin?.cleanup()
    }
}
