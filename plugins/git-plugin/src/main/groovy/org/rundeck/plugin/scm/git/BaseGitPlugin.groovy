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
import com.dtolabs.rundeck.core.plugins.configuration.Validator
import com.dtolabs.rundeck.core.plugins.views.Action
import com.dtolabs.rundeck.core.storage.ResourceMeta
import com.dtolabs.rundeck.plugins.scm.*
import com.jcraft.jsch.Session
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ListBranchCommand
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.RebaseCommand
import org.eclipse.jgit.api.RebaseResult
import org.eclipse.jgit.api.Status
import org.eclipse.jgit.api.TransportCommand
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.api.errors.JGitInternalException
import org.eclipse.jgit.errors.TransportException
import org.eclipse.jgit.diff.RawTextComparator
import org.eclipse.jgit.lib.BranchConfig
import org.eclipse.jgit.lib.ConfigConstants
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.merge.MergeStrategy
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.http.HttpConnectionFactory
import org.eclipse.jgit.transport.ssh.jsch.JschConfigSessionFactory
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.TransportHttp
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.TrackingRefUpdate
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.transport.ssh.jsch.OpenSshConfig
import org.eclipse.jgit.util.FileUtils
import org.rundeck.plugin.scm.git.config.Common
import org.rundeck.plugin.scm.git.ssh.SshjSessionFactory
import org.rundeck.storage.api.StorageException
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Common features of the import and export plugins
 */
class BaseGitPlugin {
    public static final String REMOTE_NAME = "origin"
    Git git
    Repository repo
    File workingDir
    String branch
    Map<String, String> input
    Common commonConfig
    JobFileMapper mapper
    RawTextComparator COMP = RawTextComparator.DEFAULT
    Map<String, Map> jobStateMap = Collections.synchronizedMap([:])

    /**
     * True only during the one-time bulk {@code initJobsStatus()}/{@code refreshJobsStatus()}
     * sequence run by {@code ScmLoaderService} the first time a project is loaded, when every
     * job's status is genuinely unknown. An ordinary single-job refresh (a job save, a job-page
     * cache miss, {@code cleanJobStatusCache}) installs its own per-job LOADING placeholder in
     * {@link #jobStateMap} too, but must not be mistaken for this project-wide condition - doing
     * so made the project's git status (and anything that reads it, e.g. commit/push actions)
     * report LOADING, with no git status attached, for the duration of any unrelated job's
     * refresh.
     */
    protected volatile boolean bulkStatusLoading = false

    /**
     * The exact job-list instance most recently passed to {@code initJobsStatus()}. {@code
     * ScmLoaderService} calls {@code initJobsStatus(joblist)} then {@code refreshJobsStatus(joblist)}
     * back to back with that same list reference, so {@code refreshJobsStatus} uses this to tell
     * that matching completion call apart from an unrelated one for a different job subset (e.g.
     * {@code ImportJobs.performAction} calling {@code refreshJobsStatus} after an import, possibly
     * while the project's own bulk load is still in flight) - only the matching call may clear
     * {@link #bulkStatusLoading}, so an unrelated refresh can't end it early.
     * <p>
     * Identity is deliberate: a flag simply cleared in the {@code finally} of whichever refresh runs
     * first would let that unrelated refresh end the bulk load and release its writer registration
     * early. If the matching call never comes, the cost is bounded: {@link #beginBulkWrite()} replaces
     * and releases any earlier registration, so at most one is held, and a failing
     * {@code initJobsStatus} releases it.
     */
    protected volatile List bulkStatusLoadingJobs = null

    BaseGitPlugin(Common commonConfig) {
        this.input = commonConfig.rawInput
        this.commonConfig = commonConfig
    }

    /**
     * Creates a stable copy of the job state map for safe iteration.
     *
     * @return a snapshot preserving the map's iteration order
     */
    protected Map<String, Map> snapshotJobStateMap() {
        synchronized (jobStateMap) {
            return new LinkedHashMap<String, Map>(jobStateMap)
        }
    }

    Map<String, String> getSshConfig() {
        def config = [:]

        if (commonConfig.strictHostKeyChecking in ['yes', 'no']) {
            config['StrictHostKeyChecking'] = commonConfig.strictHostKeyChecking
        }
        config
    }

    /**
     * maps output file to an AtomicLong used for synchronization and
     * only serializing monotonically increasing revision for the job
     */
    ConcurrentMap<File, AtomicLong> fileSerializeRevisionCounter = new ConcurrentHashMap<>()

    /**
     * Get an AtomicLong used for synchronization and comparing
     * serialized revision number of the file.
     *
     * @param outfile the target file
     * @return atomic long for file serialization revision number
     */
    void resetFileCounterFor(File outfile) {
        fileSerializeRevisionCounter.remove(outfile)
    }
    /** Number of stripes in {@link #fileLocks}; a fixed bound, so lock memory never grows with job count. */
    private static final int FILE_LOCK_STRIPES = 64

    /**
     * Stable, bounded lock stripes for job files. Unlike the revision counters in
     * {@link #fileSerializeRevisionCounter}, which are removed and recreated when a job's status is
     * reset, these are never replaced, so two callers locking the same file always contend on the
     * same monitor.
     */
    private final Object[] fileLocks = (0..<FILE_LOCK_STRIPES).collect { new Object() } as Object[]

    /** Bumped on every file deletion; a writer captures it before it starts and compares under the lock. */
    private final AtomicLong deleteEpoch = new AtomicLong()
    /**
     * Epoch of the last deletion of each job file, keyed by absolute path. An entry exists only
     * while some writer that began before that deletion is still running (see {@link #activeWriters});
     * it is retired as soon as none is. All changes happen under the {@code activeWriters} monitor.
     */
    private final ConcurrentMap<String, Long> deletedAt = new ConcurrentHashMap<>()
    /** Delete-epoch at which each in-flight {@link #serialize} call began, with a count per epoch. */
    private final TreeMap<Long, Integer> activeWriters = new TreeMap<>()
    /** A rename away from a path: when it happened and the highest job revision that moved away. */
    private static class MovedAway {
        final long epoch
        final long revision
        /** The moved job, or null when unknown; scopes the retained revision to that job's lifecycle. */
        final String jobId
        MovedAway(long epoch, long revision, String jobId) { this.epoch = epoch; this.revision = revision; this.jobId = jobId }
    }
    /** Key prefix, in the epoch buckets, of a {@link MovedAway} record. */
    private static final String MOVED_PREFIX = 'mv:'
    /**
     * For a path removed by a rename, the rename record. Kept apart from {@link #deletedAt}, which holds
     * only genuine deletions, so a rename never changes when a retained DELETE happened. Guarded by {@code activeWriters}.
     */
    private final Map<String, MovedAway> movedAway = new HashMap<>()
    /** Most jobs whose newest move is remembered; the least recently noted is dropped beyond this. */
    public static final int MAX_LATEST_MOVES = 1024
    /** A job's newest noted move: its revision and destination path. */
    private static class LatestMove {
        final long revision
        final String path
        LatestMove(long revision, String path) { this.revision = revision; this.path = path }
    }
    /**
     * Newest move noted per job. It cannot be retired by writer activity: a handler for an older move may
     * register at any later time, and needs this entry to know it is superseded. Bounded instead
     * (ponytail: LRU of {@link #MAX_LATEST_MOVES} jobs; a superseded handler delayed past that many other
     * jobs' moves is no longer recognised). Guarded by {@code activeWriters}.
     */
    private final Map<String, LatestMove> latestMoves = new LinkedHashMap<String, LatestMove>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, LatestMove> eldest) {
            return size() > BaseGitPlugin.MAX_LATEST_MOVES
        }
    }
    /** Retained deletion keys indexed by their epoch, so retirement visits only eligible buckets. Guarded by {@code activeWriters}. */
    private final TreeMap<Long, Set<String>> deletionBuckets = new TreeMap<>()
    /** Registration held from {@code initJobsStatus} until its matching refresh. Guarded by {@code activeWriters}. */
    private Long bulkWriteToken = null

    /**
     * Record, while holding the file's lock, that the job file was deleted, so a writer that began
     * before this point is recognised as stale and does not recreate the file. Nothing is kept when
     * no such writer is running.
     *
     * @param file the deleted job file
     */
    protected void markFileDeleted(File file) {
        markDeleted(file.absolutePath, null, null)
    }

    /**
     * Record that a job's file was removed because the job moved to another path at the given revision
     * (not because the job was deleted). A writer for that revision or an older one that began before
     * this point is stale and rejected; a writer for a newer revision is not, since the job may have
     * moved back to this path.
     *
     * @param file the job's old file
     * @param revision the job version of the rename that removed it
     */
    protected void markFileMovedAway(File file, long revision) {
        markFileMovedAway(file, revision, null)
    }

    /**
     * As {@link #markFileMovedAway(File, long)}, naming the moved job. A retained revision is kept only
     * for the same job and only until that job is deleted: a recreated job restarts its version sequence,
     * so an older lifecycle's higher revision must not block it.
     *
     * @param file the job's old file
     * @param revision the job version of the rename that removed it
     * @param jobId the moved job's id, or null if unknown
     */
    protected void markFileMovedAway(File file, long revision, String jobId) {
        markDeleted(file.absolutePath, revision, jobId)
    }

    /**
     * Record, under the job's status-map lock, that a job was deleted, so a status request that began
     * before this point is recognised as stale (see {@link #beginJobStatusRefresh}).
     *
     * @param jobId the deleted job's id
     */
    protected void markJobDeleted(String jobId) {
        //a recreated job restarts its version sequence, so its old move ordering no longer applies
        synchronized (activeWriters) {
            latestMoves.remove(jobId)
        }
        markDeleted('job:' + jobId, null, null)
    }

    private void markDeleted(String key, Long revision, String jobId) {
        synchronized (activeWriters) {
            long epoch = deleteEpoch.incrementAndGet()
            boolean retain = !activeWriters.isEmpty()
            if (revision == null) {
                //a genuine deletion rejects every earlier writer whatever its revision, so any rename record is redundant
                dropMovedAway(key)
                Long previous = retain ? deletedAt.put(key, epoch) : deletedAt.remove(key)
                if (previous != null) {
                    removeFromBucket(previous, key)
                }
                if (retain) {
                    addToBucket(epoch, key)
                }
            } else if (retain) {
                //an older rename finishing late must not lower the strongest retained revision
                MovedAway old = movedAway.get(key)
                dropMovedAway(key)
                //keep the old revision only within one job lifecycle: not across another job, nor past this job's DELETE
                boolean sameLifecycle = old != null && (old.jobId == null || jobId == null ||
                        (old.jobId == jobId && (deletedAt.get('job:' + jobId) ?: 0L) <= old.epoch))
                movedAway.put(key, new MovedAway(epoch, sameLifecycle ? Math.max(old.revision, revision) : revision, jobId))
                addToBucket(epoch, MOVED_PREFIX + key)
            } else {
                dropMovedAway(key)
            }
        }
    }

    private void dropMovedAway(String key) {
        MovedAway old = movedAway.remove(key)
        if (old != null) {
            removeFromBucket(old.epoch, MOVED_PREFIX + key)
        }
    }

    /** Drop one retained record. Caller holds the {@code activeWriters} monitor. */
    private void retire(String key) {
        if (key.startsWith(MOVED_PREFIX)) {
            movedAway.remove(key.substring(MOVED_PREFIX.length()))
        } else {
            deletedAt.remove(key)
        }
    }

    private void removeFromBucket(long epoch, String key) {
        Set<String> old = deletionBuckets.get(epoch)
        if (old != null) {
            old.remove(key)
            if (old.isEmpty()) {
                deletionBuckets.remove(epoch)
            }
        }
    }

    private void addToBucket(long epoch, String key) {
        Set<String> bucket = deletionBuckets.get(epoch)
        if (bucket == null) {
            bucket = new HashSet<String>()
            deletionBuckets.put(epoch, bucket)
        }
        bucket.add(key)
    }

    /** Number of latest-move entries currently retained, for tests. */
    protected int latestMoveEntryCount() {
        synchronized (activeWriters) {
            latestMoves.size()
        }
    }

    /** Number of deletion records currently retained, for tests. */
    protected int deletionRecordCount() {
        synchronized (activeWriters) {
            deletedAt.size() + movedAway.size()
        }
    }

    /** Token of the writer registration held by the current thread's {@link #asWriter} call, if any. */
    private final ThreadLocal<Long> ambientWriteToken = new ThreadLocal<>()

    /**
     * Run a block as one registered writer from its first line, so a DELETE that completes while the
     * block is still doing its own lookups, before it reaches {@link #serialize}, still marks it stale.
     * Any {@link #serialize} call made on this thread inside the block uses this registration instead
     * of taking a new one. Nestable.
     * <p>
     * Callers wrap a separate {@code protected} method rather than inlining the body in the closure
     * (for example {@code jobChanged} calls {@code asWriter { handleJobChanged(...) }}). That is
     * deliberate: a Groovy closure cannot call a private method on an instance of a subclass, such
     * as the anonymous subclasses the specs use to pause a thread, and a {@code return} inside a
     * closure leaves only the closure. Keep the body in a protected method.
     *
     * @param block work that may end in a job file write
     * @return the block's result
     */
    protected Object asWriter(Closure block) {
        Long outer = ambientWriteToken.get()
        if (outer != null) {
            return block.call()
        }
        long token = beginWrite()
        ambientWriteToken.set(token)
        try {
            return block.call()
        } finally {
            //the registration in force now, which restartWriter() may have replaced
            long current = ambientWriteToken.get()
            ambientWriteToken.remove()
            endWrite(current)
        }
    }

    /**
     * Replace this thread's {@link #asWriter} registration with a fresh one taken now. For a handler
     * that has itself just recorded a deletion and then needs to refresh state afterwards: that
     * later work is not stale with respect to its own deletion.
     */
    protected void restartWriter() {
        Long old = ambientWriteToken.get()
        if (old == null) {
            return
        }
        ambientWriteToken.set(beginWrite())
        endWrite(old.longValue())
    }

    private long beginWrite() {
        synchronized (activeWriters) {
            long startedAt = deleteEpoch.get()
            activeWriters.put(startedAt, (activeWriters.get(startedAt) ?: 0) + 1)
            return startedAt
        }
    }

    private void endWrite(long startedAt) {
        synchronized (activeWriters) {
            int left = activeWriters.get(startedAt) - 1
            if (left == 0) {
                activeWriters.remove(startedAt)
            } else {
                activeWriters.put(startedAt, left)
            }
            //a record is still needed only while a writer older than it is running
            //(explicit null test: epoch 0 is a real value and Groovy's ?: would treat it as absent)
            Long oldest = activeWriters.isEmpty() ? null : activeWriters.firstKey()
            //only the buckets that became eligible are visited, not every retained record
            Map<Long, Set<String>> eligible = oldest == null ? deletionBuckets : deletionBuckets.headMap(oldest, true)
            eligible.values().each { Set<String> keys -> keys.each { retire(it) } }
            eligible.clear()
        }
    }

    /**
     * Take a writer registration that outlives one call, for a bulk status load whose
     * {@code initJobsStatus} and matching {@code refreshJobsStatus} are separate calls. Replaces and
     * releases any earlier one. Release it with {@link #endBulkWrite()}.
     */
    protected void beginBulkWrite() {
        Long previous
        synchronized (activeWriters) {
            previous = bulkWriteToken
            bulkWriteToken = beginWrite()
        }
        if (previous != null) {
            endWrite(previous.longValue())
        }
    }

    /** Release the registration taken by {@link #beginBulkWrite()}, if any. Safe to call twice. */
    protected void endBulkWrite() {
        Long token
        synchronized (activeWriters) {
            token = bulkWriteToken
            bulkWriteToken = null
        }
        if (token != null) {
            endWrite(token.longValue())
        }
    }

    /**
     * Run a block under the registration from {@link #beginBulkWrite()} when there is one, else as an
     * ordinary {@link #asWriter}. This call does not release the bulk registration.
     */
    protected Object asBulkWriter(Closure block) {
        Long token
        synchronized (activeWriters) {
            token = bulkWriteToken
        }
        if (token == null || ambientWriteToken.get() != null) {
            return asWriter(block)
        }
        ambientWriteToken.set(token)
        try {
            return block.call()
        } finally {
            ambientWriteToken.remove()
        }
    }

    /**
     * Run a block while holding the lock stripe for a job file, so a caller can make a decision and
     * the file change that depends on it one atomic step with respect to other callers locking the
     * same file (for example a refresh's ownership check plus write, and a DELETE). Reentrant. Lock
     * order: this stripe lock first, then any revision-counter monitor taken inside
     * {@link #serialize}, never the reverse.
     *
     * @param file the job file
     * @param block work to run under the lock
     * @return the block's result
     */
    protected Object withFileLock(File file, Closure block) {
        synchronized (fileLocks[(file.hashCode() & Integer.MAX_VALUE) % FILE_LOCK_STRIPES]) {
            return block.call()
        }
    }

    /**
     * Get an AtomicLong used for synchronization and comparing
     * serialized revision number of the file.
     *
     * @param outfile the target file
     * @return atomic long for file serialization revision number
     */
    private AtomicLong fileCounterFor(File outfile) {
        AtomicLong latch = fileSerializeRevisionCounter.get(outfile)
        if (latch == null) {
            latch = new AtomicLong(-1)
            AtomicLong previous = fileSerializeRevisionCounter.putIfAbsent(outfile, latch)
            if (null != previous) {
                latch = previous
            }
        }
        latch
    }

    /**
     * compareAndSet if the new value is greater than the current value
     * @param atomic atomic long
     * @param update the new value
     * @return
     */
    static boolean greaterAndSet(AtomicLong atomic, long update) {
        while (true) {
            long cur = atomic.get()
            if (update <= cur) {
                return false
            }
            //should set if it hasn't changed
            if (atomic.compareAndSet(cur, update)) {
                return true
            }
            //otherwise try again
        }
    }

    /**
     * A job-status refresh's in-progress placeholder. Uses identity equals/hashCode, not
     * LinkedHashMap's content-based one, so two concurrent refreshes with identical content
     * don't match each other - only jobStateMap.replace/remove(id, thisExactInstance) can tell
     * "my own placeholder" apart from a newer refresh's.
     * <p>
     * Note for tests: Groovy's {@code ==} on {@code def}-typed operands uses structural Map
     * comparison and bypasses this override; use {@code jobStateMap.replace/remove} instead, as
     * production code does.
     */
    static final class RefreshPlaceholder extends LinkedHashMap {
        @Override
        boolean equals(Object o) {
            this.is(o)
        }

        @Override
        int hashCode() {
            System.identityHashCode(this)
        }
    }

    /**
     * Note the destination of a job's move at the given revision. Only the newest revision seen is kept
     * (see {@link #latestMoves} for how long).
     *
     * @param jobId the job
     * @param revision the job version of the move
     * @param file the move's destination
     * @return false, recording nothing, when the job was deleted after the calling writer began
     */
    protected boolean noteLatestPath(String jobId, long revision, File file) {
        //the status-map lock, as DELETE holds while it records the deletion and drops the record, so a
        //handler that began before the DELETE cannot restore a record the DELETE just removed
        synchronized (jobStateMap) {
            if (deletedSinceStart(jobId)) {
                return false
            }
            synchronized (activeWriters) {
                LatestMove current = latestMoves.get(jobId)
                if (current == null || revision >= current.revision) {
                    latestMoves.put(jobId, new LatestMove(revision, file.absolutePath))
                }
            }
            return true
        }
    }

    /**
     * True when the file is the destination of the newest move noted for the job, so a handler for an
     * older move must not remove it.
     *
     * @param jobId the job
     * @param file a path a superseded handler is about to remove
     */
    protected boolean isLatestPath(String jobId, File file) {
        synchronized (activeWriters) {
            file.absolutePath == latestMoves.get(jobId)?.path
        }
    }

    /**
     * True when the file was deleted after the writer began, or the job's revision being written is the same
     * as or older than one that moved away from this path after the writer began.
     */
    private boolean fileDeletedAfter(File target, JobExportReference job, long startedAt) {
        String key = target.absolutePath
        if ((deletedAt.get(key) ?: 0L) > startedAt) {
            return true
        }
        MovedAway moved
        synchronized (activeWriters) {
            moved = movedAway.get(key)
        }
        return moved != null && moved.epoch > startedAt && ((Number) job.version).longValue() <= moved.revision
    }

    /**
     * True when the job's revision being written is older than its newest noted move, wherever the write
     * lands: a delayed handler or writer for an older revision cannot recreate an obsolete destination or
     * overwrite the newest export, even after the removal records for them were retired.
     */
    private boolean supersededByNewerMove(JobExportReference job) {
        if (job.version == null) {
            return false
        }
        synchronized (activeWriters) {
            LatestMove latest = latestMoves.get(job.id)
            latest != null && ((Number) job.version).longValue() < latest.revision
        }
    }

    /**
     * True when the job was deleted after a writer that began at {@code startedAt}.
     *
     * @param jobId the job id
     * @param startedAt the delete epoch the writer captured when it began
     */
    private boolean jobDeletedAfter(String jobId, long startedAt) {
        synchronized (jobStateMap) {
            (deletedAt.get('job:' + jobId) ?: 0L) > startedAt
        }
    }

    /**
     * True when the job was deleted after the calling thread's {@link #asWriter} registration began.
     * Call under the {@code jobStateMap} lock for a decision that must be atomic with DELETE.
     *
     * @param jobId the job id
     */
    protected boolean deletedSinceStart(String jobId) {
        Long token = ambientWriteToken.get()
        token != null && (deletedAt.get('job:' + jobId) ?: 0L) > token
    }

    /**
     * Install a job's LOADING placeholder, used by {@link #publishJobStatusIfCurrent} and
     * {@link #abandonJobStatusRefresh} to detect a newer refresh or deletion.
     */
    protected boolean beginJobStatusRefresh(String jobId, Map loadingMarker) {
        //checked under the status-map lock DELETE records its deletion under, so a request that began
        //before the job was deleted cannot install a fresh marker afterwards
        synchronized (jobStateMap) {
            if (deletedSinceStart(jobId)) {
                return false
            }
            jobStateMap[jobId] = loadingMarker
            return true
        }
    }

    /**
     * Publish a refresh's result only if its LOADING placeholder is still current.
     */
    protected void publishJobStatusIfCurrent(String jobId, Map loadingMarker, Map result) {
        jobStateMap.replace(jobId, loadingMarker, result)
    }

    /**
     * Clear a failed refresh's LOADING placeholder, only if it's still current.
     */
    protected void abandonJobStatusRefresh(String jobId, Map loadingMarker) {
        jobStateMap.remove(jobId, loadingMarker)
    }

    /**
     * Runs {@code action} only if the given placeholder is still current, checked and run under
     * the same lock so a concurrent refresh/deletion can't land in between. For a caller that
     * must release the lock before its own action (e.g. to avoid holding it across I/O), check
     * {@code jobStateMap.get(jobId)?.is(loadingMarker)} under {@code synchronized (jobStateMap)}
     * directly instead - this method always holds the lock across the whole action.
     */
    protected void ifCurrentRefresh(String jobId, Map loadingMarker, Closure action) {
        synchronized (jobStateMap) {
            if (jobStateMap.get(jobId)?.is(loadingMarker)) {
                action()
            }
        }
    }

    /**
     * Initialize a job-status cache entry only when one is not already present.
     *
     * <p>The synchronized wrapper used for {@link #jobStateMap} only serializes individual map
     * operations, so callers that need an atomic check-and-insert must synchronize on the shared
     * map monitor around the whole sequence.
     *
     * @param jobId job identifier
     * @param initialStatus initial cache entry, typically a LOADING placeholder
     */
    protected void initializeJobStatusIfAbsent(String jobId, Map initialStatus) {
        synchronized (jobStateMap) {
            //a job deleted after the calling bulk registration began must not get its placeholder back
            if (!jobStateMap.containsKey(jobId) && !deletedSinceStart(jobId)) {
                jobStateMap[jobId] = initialStatus
            }
        }
    }

    def serialize(
            final JobExportReference job,
            String format,
            boolean preserveId,
            boolean useSourceId,
            File outfile = null
    )
    {
        // Groovy 5 gave File an asBoolean() based on existence, so `!outfile` is now also true for
        // a non-null File whose path does not exist yet -- the normal case on job CREATE. Today the
        // only caller that supplies outfile passes mapper.fileForJob(exportReference), which is
        // exactly what this fallback recomputes, so behaviour is unchanged; test explicitly for null
        // so a future caller passing a different path cannot be silently ignored.
        //lifecycle token, taken before anything else: a DELETE completing after this point makes
        //this writer stale, whichever lock it was waiting on
        Long ambient = ambientWriteToken.get()
        long startedAt = ambient != null ? ambient.longValue() : beginWrite()
        try {
            if (outfile == null) {
                outfile = mapper.fileForJob(job)
            }
            //the file's stable lock stripe first, so a DELETE (which takes it too) cannot finish while
            //any writer is mid-write; reentrant for callers already holding it. Always taken before the
            //revision-counter monitor below, never after
            File target = outfile
            withFileLock(target) {
                //the job itself may have been deleted (or renamed away) through another path, whose
                //DELETE took a different stripe: the job-id record covers that case
                if (fileDeletedAfter(target, job, startedAt) || jobDeletedAfter(job.id, startedAt) || supersededByNewerMove(job)) {
                    logger.debug("Not writing ${target}: the job or its file was deleted after this write began")
                    return
                }
                serializeLocked(job, format, preserveId, useSourceId, target)
                //a DELETE of the job that completed during the write (under another path's lock)
                //would otherwise leave this file behind
                if (jobDeletedAfter(job.id, startedAt)) {
                    target.delete()
                    //the revision this write recorded must not make a later legitimate write here look done
                    resetFileCounterFor(target)
                }
            }
        } finally {
            if (ambient == null) {
                endWrite(startedAt)
            }
        }
    }

    protected serializeLocked(
            final JobExportReference job,
            String format,
            boolean preserveId,
            boolean useSourceId,
            File outfile
    )
    {
        AtomicLong counter = fileCounterFor(outfile)

        synchronized (counter) {
            //other threads serializing the same job must wait until we complete
            if (greaterAndSet(counter, job.version)) {
                //only bother writing the file if this rev of Job if it is newer than previously serialized rev

                if (!outfile.parentFile.isDirectory()) {
                    File parentFile = outfile.parentFile
                    AtomicLong parentCounter = fileCounterFor(parentFile)
                    synchronized (parentCounter) {
                        if (!parentFile.isDirectory()) {
                            if (!parentFile.mkdirs()) {
                                throw new ScmPluginException(
                                    "Cannot create necessary dirs to serialize file to path: ${outfile.absolutePath}"
                                )
                            }
                        }
                    }
                }

                File temp = new File(outfile.parentFile, outfile.name + ".tmp${job.version}")
                Throwable thrown = null
                try {
                    try {
                        temp.withOutputStream { out ->
                            try {
                                def sourceId = (job instanceof JobScmReference) ? job.sourceId : null
                                job.jobSerializer.serialize(
                                        format,
                                        out,
                                        preserveId,
                                        useSourceId ? (sourceId ?: job.id) : null
                                )
                            } catch (Throwable e) {
                                thrown = e
                            }
                        }
                    } catch (IOException e) {
                        throw new ScmPluginException("Failed to serialize job ${job}: ${e.message}", e)
                    }
                    if (thrown != null) {
                        throw new ScmPluginException("Failed to serialize job ${job}: ${thrown.message}", thrown)
                    }
                    if (!temp.exists() || temp.size() < 1) {
                        throw new ScmPluginException(
                                "Failed to serialize job, no content was written for job ${job}"
                        )
                    }

                    Files.move(temp.toPath(), outfile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    if (temp.exists()) {
                        temp.delete()
                    }
                }
            } else {
                //another thread already serialized this or earlier revision of the job, should not
                logger.trace("SKIP serialize[${Thread.currentThread().name}] for ${job} to ${outfile}")
            }
        }
    }

    def serializeTemp(final JobExportReference job, String format, boolean preserveId, boolean useSourceId) {
        File outfile = File.createTempFile("${this.class.name}-serializeTemp", ".${format}")
        try {
            outfile.withOutputStream { out ->
                job.jobSerializer.serialize(
                        format,
                        out,
                        preserveId,
                        (useSourceId && job instanceof JobScmReference) ? job.sourceId : null
                )
            }
        } catch (Throwable t) {
            outfile.delete()
            throw t
        }
        return outfile
    }

    def serializeAll(
            final Set<JobExportReference> jobExportReferences,
            String format,
            boolean preserveId,
            boolean useOriginal
    ) {
        //one registration for the whole batch, so a DELETE of a later job is not retired by an earlier job finishing
        asWriter { jobExportReferences.each { serialize(it, format, preserveId, useOriginal) } }
    }

    TrackingRefUpdate fetchFromRemote(ScmOperationContext context, Git git1 = null) {
        def agit = git1 ?: git
        def fetchCommand = agit.fetch()
        fetchCommand.setRemote(REMOTE_NAME)
        fetchCommand.setTimeout(commonConfig.getFetchTimeoutSeconds())
        setupTransportAuthentication(sshConfig, context, fetchCommand)
        def fetchResult
        try {
            fetchResult = fetchCommand.call()
        } catch (Exception e) {
            throw remoteAccessFailure('Failed fetch from the repository', e)
        }

        def update = fetchResult.getTrackingRefUpdate("refs/remotes/${REMOTE_NAME}/${this.branch}")

        def fetchMessage = update ? update.toString() : "No changes were found"
        getLogger().debug("fetchFromRemote: ${fetchMessage}")
        //make sure tracking is configured for the branch
        if (!remoteTrackingBranch(agit)) {
            agit.repository.config.setString(
                    ConfigConstants.CONFIG_BRANCH_SECTION,
                    branch,
                    ConfigConstants.CONFIG_KEY_REMOTE,
                    REMOTE_NAME
            )
            //if remote branch name exists, track it for merging
            def remoteRef = fetchResult.getAdvertisedRef(branch) ?:
                    fetchResult.getAdvertisedRef(Constants.R_HEADS + branch)
            if (remoteRef) {
                agit.repository.config.setString(
                        ConfigConstants.CONFIG_BRANCH_SECTION,
                        branch,
                        ConfigConstants.CONFIG_KEY_MERGE,
                        remoteRef.name
                )
            }

            agit.repository.config.save()
        }

        return update
    }
    /**
     * @param git1
     * @return remote tracking branch name, or null if tracking has not be set up
     */
    def remoteTrackingBranch(Git git1 = null) {
        def agit = git1 ?: git

        def branchConfig = new BranchConfig(agit.repository.config, branch)
        return branchConfig.getRemoteTrackingBranch()
    }

    PullResult gitPull(ScmOperationContext context, Git git1 = null) {
        def pullCommand = (git1 ?: git).pull().setRemote(REMOTE_NAME).setRemoteBranchName(branch)
        pullCommand.setTimeout(commonConfig.getFetchTimeoutSeconds())
        setupTransportAuthentication(sshConfig, context, pullCommand)
        try {
            return pullCommand.call()
        } catch (Exception e) {
            throw remoteAccessFailure('Failed pull from the repository', e)
        }
    }

    ScmExportResult gitResolve(
            final ScmOperationContext context,
            boolean rebase,
            String mergeResolutionStrategy
    ) {
        if (rebase) {
            def pullCommand = git.pull().setRemote(REMOTE_NAME).setRemoteBranchName(branch)
            pullCommand.setRebase(true)
            setupTransportAuthentication(sshConfig, context, pullCommand)
            def pullResult
            try {
                pullResult = pullCommand.call()
            } catch (Exception e) {
                throw remoteAccessFailure('Failed pull from the repository', e)
            }

            def result = new ScmExportResultImpl()
            result.success = pullResult.successful
            result.message = result.success ? "Rebase was successful" : "Rebase did not succeed"
            if (pullResult.rebaseResult) {
                result.extendedMessage = "Rebase result was: " + pullResult.rebaseResult.status?.toString()
                //get status
                boolean rebasestat = false
                if (pullResult.rebaseResult.conflicts) {
                    rebasestat = true

                    result.extendedMessage = result.extendedMessage + " Conflicts: " + pullResult.rebaseResult.conflicts
                }
                if (pullResult.rebaseResult.failingPaths) {
                    rebasestat = true
                    result.extendedMessage = result.extendedMessage + " Failures: " +
                            pullResult.rebaseResult.failingPaths
                }
                if (pullResult.rebaseResult.uncommittedChanges) {
                    rebasestat = true
                    result.extendedMessage = result.extendedMessage + " Uncommitted changes: " +
                            pullResult.rebaseResult.uncommittedChanges
                }
                if (!rebasestat) {
                    //rebase does not seem to actually include conflict info in result
                    def status = git.status().call()
                    if (status.conflicting || status.conflictingStageState) {
                        result.extendedMessage = result.extendedMessage + " Conflicts: " + status.conflictingStageState
                    }
                }
            }
            if (!result.success) {
                //abort rebase
                def abortResult = git.rebase().setOperation(RebaseCommand.Operation.ABORT).call()
                if (abortResult.status == RebaseResult.Status.ABORTED) {
                    result.message = result.message + ". Rebase automatically aborted."
                    result.extendedMessage = result.extendedMessage +
                            ". Note: local rebase was automatically aborted and restored to previous state."
                } else {
                    result.message = result.message + ". Rebase WAS NOT automatically aborted ${abortResult.status}."
                    result.extendedMessage = result.extendedMessage +
                            ". Warning: local rebase WAS NOT automatically aborted."
                }
            }
            return result
        } else {
            //fetch, then
            //merge
            fetchFromRemote(context)

            def strategy = MergeStrategy.get(mergeResolutionStrategy)
            def mergebuild = git.merge().setStrategy(strategy)
            def commit = git.repository.resolve("refs/remotes/${REMOTE_NAME}/${branch}")

            mergebuild.include(commit)

            def mergeresult = mergebuild.call()

            def result = new ScmExportResultImpl()
            result.success = mergeresult.mergeStatus.successful
            result.message = result.success ? "Merge was successful" : "Merge failed"
            result.extendedMessage = mergeresult.toString()
            return result
        }
    }

    String debugStatus(final Status status) {
        def smap = [
                conflicting          : status.conflicting,
                added                : status.added,
                changed              : status.changed,
                clean                : status.clean,
                conflictingStageState: status.conflictingStageState,
                ignoredNotInIndex    : status.ignoredNotInIndex,
                missing              : status.missing,
                modified             : status.modified,
                removed              : status.removed,
                uncommittedChanges   : status.uncommittedChanges,
                untracked            : status.untracked,
                untrackedFolders     : status.untrackedFolders,
        ]
        def sb = new StringBuilder()
        smap.each {
            sb << "${it.key}:\n"
            it.value.each {
                sb << "\t${it}\n"
            }
        }
        sb.toString()
    }

    File getLocalFileForJob(final JobReference job) {
        mapper.fileForJob(job)
    }

    String relativePath(JobReference reference) {
        mapper.pathForJob(reference)
    }
    /**
     * get RevCommit for HEAD rev of the path
     * @return RevCommit or null if HEAD not found (empty git)
     */
    RevCommit getHead() {
        GitUtil.getHead repo
    }

    ObjectId lookupId(RevCommit commit, String path) {
        GitUtil.lookupId repo, commit, path
    }

    byte[] getBytes(ObjectId id) {
        GitUtil.getBytes repo, id
    }

    int diffContent(OutputStream out, byte[] left, File right) {
        GitUtil.diffContent out, left, right, COMP
    }

    int diffContent(OutputStream out, File left, byte[] right) {
        GitUtil.diffContent out, left, right, COMP
    }

    int diffContent(OutputStream out, byte[] left, byte[] right) {
        GitUtil.diffContent out, left, right, COMP
    }

    RevCommit lastCommit() {
        GitUtil.lastCommit repo, git
    }

    /**
     * Path to last-commit index for the current HEAD. Rebuilt with one history walk whenever HEAD changes.
     */
    volatile Map lastCommitMemo = [head: null, commits: new ConcurrentHashMap<String, Optional<RevCommit>>()]
    private final Object lastCommitMemoLock = new Object()

    /**
     * Last commit that touched the path, memoized per HEAD: the first lookup after HEAD changes builds a
     * path to commit index for the whole HEAD tree with a single history walk; paths outside that tree
     * (deleted or renamed files) fall back to a per-path log from the same indexed HEAD, cached until HEAD
     * changes again. Every value in an index is therefore relative to that index's HEAD, whatever HEAD the
     * repository moves to while a lookup is in flight.
     *
     * @param path repository path
     * @return last commit touching the path, or null if none
     */
    RevCommit lastCommitForPath(String path) {
        ObjectId headId = repo.resolve(Constants.HEAD)
        if (!headId || !path) {
            return GitUtil.lastCommitForPath(repo, git, path)
        }
        Map memo = lastCommitMemo
        if (memo.head != headId) {
            memo = rebuildLastCommitMemo()
        }
        RevCommit indexedHead = memo.head
        memo.commits.computeIfAbsent(path) { String p ->
            Optional.ofNullable(GitUtil.lastCommitForPath(repo, git, indexedHead, p))
        }.orElse(null)
    }

    /**
     * Rebuild the path to commit index for the current HEAD under a lock, so concurrent readers that observe a
     * new HEAD share one history walk instead of each running their own, and a slower reader cannot publish an
     * index for an older HEAD over a newer one.
     *
     * @return the index for the HEAD resolved while holding the lock
     */
    private Map rebuildLastCommitMemo() {
        synchronized (lastCommitMemoLock) {
            RevCommit head = GitUtil.getHead(repo)
            Map memo = lastCommitMemo
            if (!head || memo.head == head) {
                return memo
            }
            Map<String, RevCommit> bulk = GitUtil.lastCommitsForPaths(repo, head, GitUtil.listPaths(git, head.tree.name))
            memo = [head: head, commits: new ConcurrentHashMap<>(bulk.collectEntries { p, c -> [p, Optional.of(c)] })]
            lastCommitMemo = memo
            return memo
        }
    }

    static String expand(final String source, final ScmUserInfo scmUserInfo) {
        def userInfoProps = ['fullName', 'firstName', 'lastName', 'email', 'userName']
        def map = userInfoProps.collectEntries { [it, scmUserInfo[it]] }
        map['login'] = map['userName']
        expand(source, map, 'user')
    }

    static String expand(final String source, final Map<String, String> data, String prefix = '') {
        data.keySet().inject(source) { String x, String y ->
            return x.replaceAll(
                    Pattern.quote('${' + (prefix ? prefix + '.' : '') + y + '}'),
                    Matcher.quoteReplacement(data[y] ?: '')
            )
        }
    }

    JobState createJobStatus(final Map map, final List<Action> actions = []) {
        //TODO: include scm status
        return new JobGitState(
                synchState: map['synch'],
                commit: map.commitMeta ? new GitScmCommit(map.commitMeta) : null,
                actions: actions
        )
    }

    /**
     * Build a job's import status from a status-cache entry.
     *
     * <p>A job's in-flight refresh placeholder (see {@code initJobStatus}) stores the export-side
     * {@link SynchState#LOADING}, which {@link ImportSynchState} has no equivalent of. A concurrent
     * status read can return that placeholder, so report it as {@link ImportSynchState#UNKNOWN}
     * rather than failing with a cast error.
     */
    JobImportState createJobImportStatus(final Map map, final List<Action> actions = [], JobRenamed jobRenamed = null) {
        //TODO: include scm status
        def synch = map['synch']
        return new JobImportGitState(
                synchState: synch == SynchState.LOADING ? ImportSynchState.UNKNOWN : synch,
                commit: map.commitMeta ? new GitScmCommit(map.commitMeta) : null,
                actions: actions,
                jobRenamed: jobRenamed
        )
    }

    /**
     * Refresh every job even if some fail. A failure in one job (for example an oversized blob
     * rejected by {@link GitUtil#getBytes}) must not abort the loop, or every later job in the batch
     * keeps the LOADING placeholder installed by initJobsStatus and reports UNKNOWN with no
     * actions. A failed job's own marker is already abandoned by refreshJobStatus, so a later
     * request retries it. The first failure is rethrown after the whole batch has been attempted.
     *
     * @param jobs jobs to refresh
     * @param refresh refreshes one job
     */
    protected void refreshEachJob(Collection jobs, Closure refresh) {
        //the whole batch is one registered writer, so a job deleted while an earlier job is being
        //refreshed is stale when its own turn comes
        asWriter { refreshEachJobRegistered(jobs, refresh) }
    }

    protected void refreshEachJobRegistered(Collection jobs, Closure refresh) {
        Throwable first = null
        jobs.each { job ->
            try {
                refresh.call(job)
            } catch (Exception e) {
                log.warn("Failed refreshing status for job ${job.id}: ${e.message}")
                if (first == null) {
                    first = e
                }
            }
        }
        if (first != null) {
            throw first
        }
    }


    Logger getLogger() {
        LoggerFactory.getLogger(this.class)
    }

    private InputStream getStoragePathStream(final ScmOperationContext context, String path) throws IOException {
        if (null == path) {
            return null
        }
        def tree = context.getStorageTree()
        if (!tree.hasResource(path)) {
            throw new ScmPluginException("Path does not exist: ${path}")
        }
        ResourceMeta contents
        try {
            contents = tree.getResource(path).getContents()
        } catch (StorageException e) {
            logger.debug("getStoragePathStream", e)
            throw new ScmPluginException(e)
        }
        return contents.getInputStream()
    }

    private byte[] loadStoragePathData(final ScmOperationContext context, String path)
            throws IOException, ScmPluginException {
        if (null == path) {
            return null
        }

        def tree = context.getStorageTree()
        if (!tree.hasResource(path)) {
            throw new ScmPluginException("Path does not exist: ${path}")
        }
        ResourceMeta contents
        try {
            contents = tree.getResource(path).getContents()
        } catch (StorageException e) {
            logger.debug("loadStoragePathData", e)
            throw new ScmPluginException(e)
        }
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream()
        contents.writeContent(byteArrayOutputStream)
        return byteArrayOutputStream.toByteArray()
    }

    /**
     * Returns {@code true} when {@code base} is an existing git workdir whose HEAD
     * is already checked out on {@code branchName}.
     */
    protected boolean workdirCheckedOutOn(File base, String branchName) {
        if (!base?.isDirectory() || !new File(base, ".git").isDirectory() || !branchName) {
            return false
        }
        def existing = null
        try {
            existing = new FileRepositoryBuilder().setGitDir(new File(base, ".git")).setWorkTree(base).build()
            return existing.getFullBranch() == "refs/heads/${branchName}"
        } catch (Exception e) {
            logger.debug("Could not read existing workdir branch at ${base}: ${e.message}", e)
            return false
        } finally {
            existing?.close()
        }
    }

    private void removeWorkdir(File base) {
        //remove the dir
        try {
            FileUtils.delete(base, FileUtils.RECURSIVE)
        } catch (IOException e) {
            logger.error("Failed to delete repo folder")
        }
    }

    protected void cloneOrCreate(final ScmOperationContext context, File base, String url, String integration) throws ScmPluginException {
        if (base.isDirectory() && new File(base, ".git").isDirectory()) {
            def arepo = new FileRepositoryBuilder().setGitDir(new File(base, ".git")).setWorkTree(base).build()
            def agit = new Git(arepo)
            //true once arepo is handed off or closed, so finally doesn't leak or double-close it
            boolean handedOff = false
            try {
                //test url matches origin
                def config = agit.getRepository().getConfig()
                def found = config.getString("remote", REMOTE_NAME, "url")
                def projectName = config.getString("rundeck", "scm-plugin", "project-name")
                def gitIntegration = config.getString("rundeck", "scm-plugin", "integration")
                if (projectName && !projectName.equals(context.frameworkProject) || gitIntegration && !gitIntegration.equals(integration)) {
                    throw new ScmPluginInvalidInput(
                            "The base directory is already in use by another project: ${projectName} with integration : ${gitIntegration}",
                            Validator.errorReport(
                                    'dir',
                                    "The base directory is already in use by another project: ${projectName} with integration : ${gitIntegration}"
                            )
                    )
                } else if (!projectName) {
                    config.setString("rundeck", "scm-plugin", "project-name", context.frameworkProject)
                    config.setString("rundeck", "scm-plugin", "integration", integration)
                    config.save()
                }
                def needsClone = false

                if (found != url) {
                    logger.debug("url differs, re-cloning ${found}!=${url}")
                    needsClone = true
                } else if (agit.repository.getFullBranch() != "refs/heads/$branch") {
                    //check same branch
                    logger.debug("branch differs, re-cloning")
                    needsClone = true
                }

                if (needsClone) {
                    //release file handles before deleting the workdir on disk
                    agit.getRepository().close()
                    //also release the plugin's current repo, if any, to avoid leaking it
                    if (repo != null) {
                        repo.close()
                    }
                    //null out so a failed performClone() below leaves no closed-repository
                    //reference for a subsequent operation to run against
                    git = null
                    repo = null
                    handedOff = true
                    removeWorkdir(base)
                    performClone(base, url, context, integration)
                    return
                }

                try {
                    fetchFromRemote(context, agit)
                } catch (ScmPluginException e) {
                    throw e
                } catch (Exception e) {
                    throw remoteAccessFailure('Failed fetch from the repository', e)
                }
                //release the plugin's current repo before replacing it, to avoid leaking it
                if (repo != null && repo != arepo) {
                    repo.close()
                }
                git = agit
                repo = arepo
                handedOff = true
            } finally {
                if (!handedOff) {
                    agit.getRepository().close()
                }
            }
        } else {
            performClone(base, url, context, integration)
        }
    }

    /** Runs the clone; a seam so tests can inject a post-clone failure. */
    protected Git runClone(org.eclipse.jgit.api.CloneCommand command) {
        return command.call()
    }

    private void performClone(File base, String url, ScmOperationContext context, String branch = this.branch, String integration) {
        logger.debug("cloning...")
        def cloneCommand = Git.cloneRepository().
                setBranch(branch).
                setRemote(REMOTE_NAME).
                setDirectory(base).
                setURI(url)
        setupTransportAuthentication(sshConfig, context, cloneCommand, url)
        try {
            git = runClone(cloneCommand)
        } catch (Exception e) {
            git = null
            throw remoteAccessFailure('Failed cloning the repository', e, branch)
        }
        try {
            git.getRepository().config.setString("rundeck", "scm-plugin", "project-name", context.frameworkProject)
            git.getRepository().config.setString("rundeck", "scm-plugin", "integration", integration)
            git.getRepository().config.save()
            repo = git.getRepository()
        } catch (Exception e) {
            git.getRepository().close()
            git = null
            repo = null
            //writing .git/config is local disk I/O, not a remote-access failure - using
            //remoteAccessFailure() here would mislabel it if GitTransportErrors' sensitive-failure
            //check ever widens to catch a plain IOException
            throw localIoFailure('Failed configuring cloned repository', e)
        }
    }

    protected boolean existBranch(String remoteName) {
        List<Ref> call = git.branchList().setListMode(ListBranchCommand.ListMode.ALL).call()
        for (Ref ref : call) {
            if (remoteName == ref.getName()) {
                return true
            }
        }
        return false
    }

    /**
     * Query the remote for branch heads, unlike {@link #existBranch(String)} which only checks local refs.
     */
    protected boolean remoteBranchExists(ScmOperationContext context, String url, String branchName)
            throws ScmPluginException {
        def command = Git.lsRemoteRepository().setRemote(url).setHeads(true)
        setupTransportAuthentication(sshConfig, context, command, url)
        try {
            return command.call().any { it.name == Constants.R_HEADS + branchName }
        } catch (Exception e) {
            throw remoteAccessFailure("Failed checking remote branch ${branchName}", e, branchName)
        }
    }

    /**
     * Checks whether the given throwable (or any cause in its chain) indicates that the specified
     * remote branch does not exist in the upstream repository.
     *
     * @param t          the throwable to inspect, including its cause chain
     * @param branchName the remote branch name to look for in the error message
     * @return {@code true} if a {@link TransportException} in the cause chain reports the branch
     *         is not found in the upstream; {@code false} otherwise
     */
    protected static boolean isMissingRemoteBranch(Throwable t, String branchName) {
        Throwable current = t
        while (current) {
            if (current instanceof TransportException) {
                def msg = current.message ?: ''
                if (msg.contains('not found in upstream') &&
                        (msg.contains("'${branchName}'") || msg.contains(branchName))) {
                    return true
                }
            }
            current = current.cause
        }
        return false
    }

    /**
     * Creates {@code newBranch} from the remote base, pushes it, and only then checks
     * it out locally. The checkout keeps HEAD on the new branch so a follow-up
     * {@link #cloneOrCreate} does not treat the workdir as a branch mismatch and
     * delete it. It deliberately runs after the push is validated: leaving HEAD on
     * the base branch when the push is rejected lets the next initialize detect the
     * mismatch and fail again, instead of succeeding with a branch that exists only
     * locally.
     */
    protected void createBranch(ScmOperationContext context, String newBranch, String baseBranch) {
        def createCommand = git.branchCreate()
                .setName(newBranch)
                .setStartPoint("${REMOTE_NAME}/${baseBranch}")
                .setForce(true)

        try {
            createCommand.call()
        } catch (Exception e) {
            logger.debug("Failed creating branch ${newBranch}: ${e.message}", e)
            throw new ScmPluginException("Failed creating branch ${newBranch}: ${e.message}", e)
        }
        def pushb = git.push()
        pushb.setRemote(REMOTE_NAME)
        pushb.add(newBranch)
        setupTransportAuthentication(sshConfig, context, pushb)

        def push
        try {
            push = pushb.call()
        } catch (Exception e) {
            throw remoteAccessFailure('Failed push to remote', e, newBranch)
        }
        def updates = (push*.remoteUpdates).flatten()
        def failedUpdates = updates.findAll { it.status != RemoteRefUpdate.Status.OK }
        if (failedUpdates) {
            throw new ScmPluginException("Failed push to remote: " + failedUpdates)
        }

        try {
            git.checkout().setName(newBranch).call()
        } catch (Exception e) {
            logger.debug("Failed checking out branch ${newBranch}: ${e.message}", e)
            throw new ScmPluginException("Failed checking out branch ${newBranch}: ${e.message}", e)
        }
    }

    /**
     * Configure authentication for the git command depending on the configured ssh private Key storage path, or password
     *
     * @param u
     * @param context
     * @param command
     */
    void setupTransportAuthentication(
            Map<String, String> sshConfig,
            ScmOperationContext context,
            TransportCommand command,
            String url = null
    )
            throws ScmPluginException {
        if (!url) {
            url = command.repository.config.getString('remote', REMOTE_NAME, 'url')
        }
        if (!url) {
            throw new NullPointerException("url for remote was not set")
        }

        URIish u = new URIish(url)
        GitScmSecurityConfig security = enforceUrlPolicy(context, u)
        logger.debug("transport url ${u}, scheme ${u.scheme}, user ${u.user}")
        TransportConfigCallback authCallback = null
        if ((u.scheme == null || u.scheme == 'ssh') && u.user && commonConfig.sshPrivateKeyPath) {
            logger.debug("using ssh private key path ${commonConfig.sshPrivateKeyPath}")
            //setup ssh key authentication
            def expandedPath = expandContextVarsInPath(context, commonConfig.sshPrivateKeyPath)
            def keyData = loadStoragePathData(context, expandedPath)

            authCallback = new TransportConfigCallback() {
                @Override
                void configure(final Transport transport) {
                    if (transport instanceof SshTransport) {
                        SshTransport sshTransport = (SshTransport) transport
                        sshTransport.setSshSessionFactory(new SshjSessionFactory(keyData, sshConfig))
                    }
                }
            }
        } else if (u.user && commonConfig.gitPasswordPath) {
            //setup password authentication
            logger.debug("using password path ${commonConfig.gitPasswordPath}")
            def expandedPath = expandContextVarsInPath(context, commonConfig.gitPasswordPath)

            def data = loadStoragePathData(context, expandedPath)
            authCallback = new TransportConfigCallback() {
                @Override
                void configure(final Transport transport) {
                    if (transport instanceof SshTransport) {
                        SshTransport sshTransport = (SshTransport) transport
                        sshTransport.setSshSessionFactory(new JschConfigSessionFactory() {
                            @Override
                            protected void configure(final OpenSshConfig.Host hc, final Session session) {
                                sshConfig.each { k, v ->
                                    session.setConfig(k, v)
                                }
                            }
                        })
                    }
                }
            }

            if (null != data && data.length > 0) {
                def pass = new String(data)
                command.setCredentialsProvider(new UsernamePasswordCredentialsProvider(u.user, pass))
            }
        }
        applyTransportCallback(command, authCallback, security)
    }

    /**
     * Applies the scheme allowlist and, when enabled, the internal-address block before a remote call.
     *
     * @param context SCM operation context; its property retriever supplies framework.properties
     * @param uri parsed Git remote
     * @return the config that was enforced
     */
    private GitScmSecurityConfig enforceUrlPolicy(ScmOperationContext context, URIish uri) {
        GitScmSecurityConfig security = GitScmSecurityConfig.resolve(context?.runtimePropertyRetriever)
        GitUrlPolicy.assertAllowed(uri, security)
        if (security.blockInternalAddresses && uri.host) {
            try {
                InternalAddressGuard.assertPublicHost(uri.host)
            } catch (UnknownHostException e) {
                logger.warn("Git host could not be resolved: ${uri.host}", e)
                throw new ScmPluginException(GitTransportErrors.GENERIC_ACCESS_MESSAGE, e)
            } catch (IOException e) {
                logger.warn("Git host blocked: ${uri.host}", e)
                throw new ScmPluginException(InternalAddressGuard.HOST_NOT_ALLOWED, e)
            }
        }
        return security
    }

    private static void applyTransportCallback(
            TransportCommand command,
            TransportConfigCallback authCallback,
            GitScmSecurityConfig security
    ) {
        if (security.blockInternalAddresses) {
            HttpConnectionFactory blockingFactory = new BlockingHttpConnectionFactory()
            command.setTransportConfigCallback(new TransportConfigCallback() {
                @Override
                void configure(final Transport transport) {
                    if (authCallback != null) {
                        authCallback.configure(transport)
                    }
                    if (transport instanceof TransportHttp) {
                        ((TransportHttp) transport).setHttpConnectionFactory(blockingFactory)
                    }
                }
            })
        } else if (authCallback != null) {
            command.setTransportConfigCallback(authCallback)
        }
    }

    /**
     * Builds the exception returned to the UI and API for a failed remote Git call.
     * Transport failures that would disclose a response body or a port-scan result are replaced
     * with a generic message. The original exception is written to the server log.
     *
     * @param action short description of the operation, without the remote error text
     * @param error the failure
     * @param branchName branch used to recognize a missing-remote-branch error
     * @return exception safe to surface to the caller
     */
    /**
     * @param error failure shown in SCM status
     * @return message safe for the UI and API
     */
    protected String visibleRemoteMessage(Exception error) {
        String safe = GitTransportErrors.userFacing(error, branch)
        return safe != null ? safe : error.message
    }

    /**
     * @param error a failure, possibly wrapped for the UI
     * @param type expected failure type
     * @return {@code true} when {@code error} or one of its causes is an instance of {@code type}
     */
    protected static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error
        while (current != null) {
            if (type.isInstance(current)) {
                return true
            }
            //a redacted failure no longer has the original cause, but remembers what it was
            if (current instanceof GitFailureException &&
                    ((GitFailureException) current).causeTypes.any { type.isAssignableFrom(it) }) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * Removes URL user information so a password embedded in a Git URL is not written to the log.
     */
    private static String redactUserInfo(String text) {
        if (!text) {
            return text
        }
        return text.replaceAll('://[^/\\s@]*@', '://')
    }

    /**
     * True when any message anywhere in {@code error}'s cause/suppressed graph (including its own)
     * would be changed by {@link #redactUserInfo} - i.e. carries URL user info. A safe outer message
     * can wrap a credential-bearing cause or suppressed exception, and logging or retaining the
     * original throwable would then print that credential in the stack trace.
     */
    private static boolean carriesUserInfo(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>())
        Deque<Throwable> pending = new ArrayDeque<Throwable>()
        if (error != null) {
            pending.push(error)
        }
        while (!pending.isEmpty()) {
            Throwable current = pending.pop()
            if (!seen.add(current)) {
                continue
            }
            if (current.message != redactUserInfo(current.message)) {
                return true
            }
            if (current.cause != null) {
                pending.push(current.cause)
            }
            current.suppressed.each { pending.push(it) }
        }
        return false
    }

    /** Git failure types a caller classifies a wrapped failure by; see {@link GitFailureException}. */
    private static final List<Class<? extends Throwable>> CLASSIFIED_CAUSES = [
            JGitInternalException, GitAPIException, TransportException
    ]

    /**
     * A failure wrapper that records which of {@link #CLASSIFIED_CAUSES} its original cause was, so
     * {@link #causedBy} can still classify it after the cause was replaced by a {@link RedactedCause}.
     * Only those types are preserved, which are the ones callers ask about.
     */
    static class GitFailureException extends ScmPluginException {
        final Set<Class<? extends Throwable>> causeTypes

        GitFailureException(String message, Throwable cause, Set<Class<? extends Throwable>> causeTypes) {
            super(message, cause)
            this.causeTypes = causeTypes
        }
    }

    /**
     * Stands in for a cause whose own message carried a credential: keeps the original's type name and
     * stack trace (a stack trace holds class, method, file and line only, never message text) but not
     * its message or its own causes.
     */
    static class RedactedCause extends Exception {
        RedactedCause(String message, StackTraceElement[] stackTrace) {
            super(message, null, false, true)
            setStackTrace(stackTrace)
        }
    }

    /** Result of {@link #redact}: the safe text, whether anything was redacted, and the cause to keep. */
    private static class Redaction {
        String actionText
        String detail
        boolean redacted
        Throwable cause
        Set<Class<? extends Throwable>> causeTypes

        String getLine() {
            "${actionText}: ${detail}"
        }
    }

    /**
     * Redact URL user info from an action and its failure. When anything anywhere in the failure's
     * cause/suppressed graph carried it, the original throwable must not be logged or retained (its
     * message or stack trace would print the credential), so a {@link RedactedCause} replaces it.
     */
    private static Redaction redact(String action, Exception error) {
        Redaction r = new Redaction(actionText: redactUserInfo(action), detail: redactUserInfo(error?.message))
        r.redacted = r.actionText != action || r.detail != error?.message || carriesUserInfo(error)
        r.causeTypes = CLASSIFIED_CAUSES.findAll { causedBy(error, it) } as Set
        r.cause = !r.redacted || error == null ? error :
                new RedactedCause("${error.class.name}: ${r.detail}", error.stackTrace)
        return r
    }

    /**
     * Log a failure line, passing the throwable only when nothing was redacted: otherwise its own
     * (unredacted) message or stack trace would print the credential the line just hid.
     */
    private void logFailure(boolean warn, Redaction r, Exception error) {
        if (warn) {
            r.redacted ? logger.warn(r.line) : logger.warn(r.line, error)
        } else {
            r.redacted ? logger.debug(r.line) : logger.debug(r.line, error)
        }
    }

    ScmPluginException remoteAccessFailure(String action, Exception error, String branchName = branch) {
        String safe = GitTransportErrors.userFacing(error, branchName)
        Redaction r = redact(action, error)
        logFailure(safe != null, r, error)
        return new GitFailureException(safe ?: r.line, r.cause, r.causeTypes)
    }

    /**
     * Wrap a failure from local git repository I/O (e.g. writing .git/config), redacting any
     * credentials embedded in the action text or exception message. Deliberately does not route
     * through {@link #remoteAccessFailure} - that helper's generic-message substitution is scoped
     * to actual network transport failures, and reusing it for a local I/O failure would mislabel
     * it as a remote-access problem to the user.
     */
    ScmPluginException localIoFailure(String action, Exception error) {
        Redaction r = redact(action, error)
        logFailure(true, r, error)
        return new GitFailureException(r.line, r.cause, r.causeTypes)
    }

    /**
     * Expand variable references in the storage path, such as ${user.name} and ${project}* @param context
     * @param path
     * @return
     */
    public static String expandContextVarsInPath(ScmOperationContext context, String path) {
        if (null === path || !path) {
            return null
        }
        expand(expand(path, context.userInfo), [project: context.frameworkProject])
    }

    /**
     * Checks if the user in context has access to the configured key or password of the common config
     * @param ctx: ScmConfigurationContext
     * @return true / false
     */
    protected Boolean userHasAccessToCommonConfigKeyOrPassword(ScmOperationContext ctx) {
        if (!ctx || !ctx.getUserInfo().userName) {
            return false
        }
        logger.debug("Checking if user has access to the configured SCM key/password.")
        def userStorageTree = ctx.getStorageTree()
        def scmAuthPath = commonConfig?.sshPrivateKeyPath ? commonConfig?.sshPrivateKeyPath : commonConfig?.gitPasswordPath
        if (!scmAuthPath) {
            return true
        }
        def expandedAuthPath = expandContextVarsInPath(ctx, scmAuthPath)
        if (expandedAuthPath !== null && userStorageTree.hasPath(expandedAuthPath)) {
            logger.debug("User has access to the configured SCM key/password, sending job status.")
            return true
        } else {
            logger.debug("User don't have access to the configured SCM key/password yet.")
            return false
        }
    }
}
