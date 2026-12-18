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
import com.dtolabs.rundeck.core.jobs.JobRevReference
import com.dtolabs.rundeck.core.plugins.views.Action
import com.dtolabs.rundeck.core.plugins.views.BasicInputView
import com.dtolabs.rundeck.plugins.scm.*
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.Status
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.diff.DiffEntry
import org.eclipse.jgit.lib.BranchTrackingStatus
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.treewalk.filter.PathFilterGroup
import org.eclipse.jgit.util.FileUtils
import org.rundeck.plugin.scm.git.config.Import
import org.rundeck.plugin.scm.git.imp.actions.FetchAction
import org.rundeck.plugin.scm.git.imp.actions.ImportJobs
import org.rundeck.plugin.scm.git.imp.actions.PullAction
import org.rundeck.plugin.scm.git.imp.actions.SetupTracking
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Import jobs via git
 */
class GitImportPlugin extends BaseGitPlugin implements ScmImportPlugin {
    static final Logger log = LoggerFactory.getLogger(GitImportPlugin)
    public static final String ACTION_INITIALIZE_TRACKING = 'initialize-tracking'
    /**
     * @deprecated use {@link #ACTION_IMPORT_JOBS}
     */
    public static final String ACTION_IMPORT_ALL = 'import-all'
    public static final String ACTION_IMPORT_JOBS = 'import-jobs'
    public static final String ACTION_PULL = 'remote-pull'
    public static final String ACTION_FETCH = 'remote-fetch'
    public static final String PLUGIN_INTEGRATION = 'import'
    boolean inited
    List<String> trackedItems = null
    Import config
    /**
     * path -> commitId, tracks which commits were imported, if path has a newer commit ID, then
     * it needs to be imported.
     */
    ImportTracker importTracker = new ImportTracker()

    protected Map<String, GitImportAction> actions = [:]

    GitImportPlugin(final Import config, List<String> trackedItems) {
        super(config)
        this.config = config
        this.trackedItems = trackedItems
    }

    @Override
    ScmExportResult scmImport(
            final ScmOperationContext context,
            final String actionId,
            final JobImporter importer,
            final List<String> selectedPaths,
            final Map<String, String> input
    ) throws ScmPluginException {
        return actions[actionId]?.performAction(context, this, importer, selectedPaths, input)
    }

    @Override
    ScmExportResult scmImport(
        final ScmOperationContext context,
        final String actionId,
        final JobImporter importer,
        final List<String> selectedPaths,
        final List<String> deletedJobs,
        final Map<String, String> input
    ) throws ScmPluginException {
        if (actionId in [ACTION_IMPORT_ALL, ACTION_IMPORT_JOBS]) {
            deletedJobs.each { jobid ->
                jobStateMap.remove(jobid)
            }
            return ((ImportJobs) actions[ACTION_IMPORT_JOBS]).performAction(
                context,
                this,
                importer,
                selectedPaths,
                deletedJobs,
                input
            )
        } else {
            log.debug("deletedJobs list to non import action, ignored")
            actions[actionId]?.performAction(context, this, importer, selectedPaths, input)
        }
    }

    void initialize(final ScmOperationContext context) {
        setup(context)
        actions = [
                (ACTION_INITIALIZE_TRACKING): new SetupTracking(
                        ACTION_INITIALIZE_TRACKING,
                        "Select Files to Import",
                        "Choose files and options for importing",
                        "glyphicon-cog"
                ),
                (ACTION_IMPORT_JOBS)         : new ImportJobs(
                    ACTION_IMPORT_JOBS,
                        "Import Remote Changes",
                        "Import Changes",
                        null
                ),
                // preserve compatibility with action name 'import-all'
                (ACTION_IMPORT_ALL)         : new ImportJobs(
                        ACTION_IMPORT_ALL,
                        "Import Remote Changes",
                        "Import Changes",
                        null
                ),
                (ACTION_PULL)               : new PullAction(
                        ACTION_PULL,
                        "Pull Remote Changes",
                        "Synch incoming changes from Remote"
                ),
                (ACTION_FETCH)               : new FetchAction(
                        ACTION_FETCH,
                        "Fetch Remote Changes",
                        "Fetch changes from Remote for local comparison"
                ),
        ]
    }

    void setup(final ScmOperationContext context) throws ScmPluginException {
        if (inited) {
            log.debug("already inited, not doing setup")
            return
        }

        File base = new File(config.dir)
        mapper = new TemplateJobFileMapper(expand(config.pathTemplate, [format: config.format], "config"), base)

        this.branch = config.branch
        cloneOrCreate(context, base, config.url, PLUGIN_INTEGRATION)

        workingDir = base

        SetupTracking.setupWithInput(this, this.trackedItems, config.rawInput)

        inited = true
    }

    @Override
    void cleanup() {
        git?.getRepository()?.close()
    }

    @Override
    void totalClean() {
        git?.getRepository()?.close()
        File base = new File(config.dir)
        try {
            FileUtils.delete(base, FileUtils.RECURSIVE)
        } catch (IOException e) {
            logger.error("Failed to delete repo folder")
        }
    }

    @Override
    ScmImportSynchState getStatus(ScmOperationContext context) {
        return getStatusInternal(context, config.shouldFetchAutomatically())
    }

    GitImportSynchState getStatusInternal(ScmOperationContext context, boolean performFetch) {
        // look for any unimported paths
        if (!config.shouldUseFilePattern() && !trackedItems) {
            return null
        }

        if (bulkStatusLoading) {
            //an import-side state: returning the export-side GitExportSynchState from here fails the
            //GitImportSynchState return cast. ImportSynchState has no LOADING value, so report
            //UNKNOWN and flag it loading
            return new GitImportSynchState(state: ImportSynchState.UNKNOWN, loading: true)
        }

        def msgs = []
        if (performFetch) {
            try {
                fetchFromRemote(context)
                if (config.shouldPullAutomatically()) {
                    actions[ACTION_PULL].performAction(context, this, null, null, null)
                }
            } catch (Exception e) {
                msgs << "Fetch from the repository failed: ${visibleRemoteMessage(e)}"
                logger.error("Failed fetch from the repository: ${e.message}", e)
                // Short-circuit: skip expensive tree walk when the remote is unreachable.
                throw new ScmPluginException(msgs.join(', '))
            }
        }

        int importNeeded = 0
        int notFound = 0
        int deleted = 0
        log.debug("import tracker: ${importTracker}")
        Set<String> expected = new HashSet(importTracker.trackedPaths())
        Set<String> newitems = new HashSet()
        Set<String> renamed = new HashSet()
        Set<String> notExpected = new HashSet()
        importTracker.trackedPaths().each {
            def commitId = importTracker.trackedCommit(it)
            if (commitId) {
                def gitCommit = GitUtil.getCommit(repo, commitId)
                if (!gitCommit) {
                    notExpected.add(it)
                }
            }
        }

        Map<String, Map> jobStateSnapshot = snapshotJobStateMap()
        Map jobsCache = jobStateSnapshot.collectEntries {key, value -> [value.path, value]}

        walkTreePaths('HEAD^{tree}', true) { TreeWalk walk ->
            def tracked = false
            if (expected.contains(walk.getPathString())) {
                // saw an existing tracked item
                expected.remove(walk.getPathString())
                def jobSatus = jobsCache[walk.getPathString()]
                if (jobSatus && jobSatus["synch"] == ImportSynchState.IMPORT_NEEDED) {
                    importNeeded++
                    tracked = true
                }
            } else if (importTracker.wasRenamed(walk.getPathString())) {
                // item is tracked to a job which was renamed
                expected.remove(importTracker.renamedValue(walk.getPathString()))
                renamed.add(walk.getPathString())
                tracked = true
            } else if (importTracker.trackedItemIsUnknown(walk.getPathString())) {
                // path is new and needs import
                newitems.add(walk.getPathString())
                notFound++
                tracked = true
            }
            if (notExpected.contains(walk.getPathString())) {
                notExpected.remove(walk.getPathString())
                tracked = true
            }
            String trackedJobId = !tracked ? importTracker.trackedJob(walk.getPathString()) : null
            Map jobState = trackedJobId ? jobStateSnapshot.get(trackedJobId) : null
            if(!tracked && jobState){

                def originalValue = importTracker.originalValue(walk.getPathString())
                def renamedJob = null
                if (originalValue) {
                    renamedJob = importTracker.wasRenamed(originalValue)
                    if (renamedJob) {
                        // item is tracked to a job which was renamed
                        expected.remove(originalValue)
                        renamed.add(walk.getPathString())
                        tracked = true
                    }
                }
                if(!renamedJob){
                    if(!ImportSynchState.CLEAN.equals(jobState.get("synch"))){
                        importNeeded++
                    }
                }
            }
        }

        expected.removeAll(notExpected)
        // find any paths we are tracking that are no longer present
        if (expected) {
            // deleted paths
            deleted = expected.size()
            log.debug("deleted files ${expected}")
        }
        def state = new GitImportSynchState()
        state.importNeeded = importNeeded
        state.notFound = notFound
        state.deleted = deleted

        // compare to tracked branch
        def bstat = BranchTrackingStatus.of(repo, branch)
        state.branchTrackingStatus = bstat
        if (bstat && bstat.behindCount > 0 && !config.shouldPullAutomatically()) {
                state.state = ImportSynchState.REFRESH_NEEDED
        } else if (importNeeded || renamed || notFound) {
            state.state = ImportSynchState.IMPORT_NEEDED
        } else if (deleted) {
            state.state = ImportSynchState.DELETE_NEEDED
        } else {
            state.state = ImportSynchState.CLEAN
        }

        if (bstat && bstat.behindCount > 0 && !config.shouldPullAutomatically()) {
            msgs << "${bstat.behindCount} changes from remote need to be pulled"
        }
        if (importNeeded) {
            msgs << "${importNeeded} file(s) need to be imported"
        }
        if (renamed) {
            msgs << "${renamed.size()} file(s) were renamed"
        }
        if (notFound) {
            msgs << "${notFound} unimported file(s) found"
        }
        if (deleted) {
            msgs << "${deleted} tracked file(s) were deleted"
        }
        state.message = msgs.join(', ')
        return state
    }

    private String createStatusCacheIdent(JobRevReference job, RevCommit commit) {
        def ident = job.id + ':' +
                String.valueOf(job.version) +
                ':' +
                (commit ? commit.name : '')
        ident
    }

    private getCachedStatusIfValid(final JobScmReference job, final String originalPath) {
        def path = relativePath(job)
        def state = jobStateMap[job.id]

        if (state && state.synch == SynchState.LOADING) {
            return state
        }

        def commit = lastCommitForPath(path)
        String ident = createStatusCacheIdent(job, commit)

        if (state && state.ident == ident) {
            log.debug("getCachedStatusIfValid(${ident}): FOUND for path $path")
            return state
        }
        log.debug("getCachedStatusIfValid(${ident}): (no) for path $path")

        null
    }

    private refreshJobStatus(final JobScmReference job, final String originalPath) {
        // mark as loading rather than removing, so a concurrent initJobsStatus() can't re-insert a
        // stale placeholder after this refresh completes. Installed before any lookup below, so a
        // DELETE (or rename) landing during those lookups removes this marker and thereby
        // invalidates this whole refresh, instead of it installing a fresh marker afterwards that
        // passes every ownership check and re-tracks/re-caches the deleted job
        Map loadingMarker = initJobStatus(job)
        if (!beginJobStatusRefresh(job.id, loadingMarker)) {
            //the job was deleted after this request began: nothing to refresh, track or publish
            return loadingMarker
        }

        try {
            def previousImportCommit = job.scmImportMetadata?.commitId ? GitUtil.getCommit(
                    repo,
                    job.scmImportMetadata.commitId
            ) : null

            def path = getRelativePathForJob(job)

            return doRefreshJobStatus(job, originalPath, path, previousImportCommit, loadingMarker)
        } catch (Throwable t) {
            // clear our own placeholder only, so a later request retries instead of getting stuck
            abandonJobStatusRefresh(job.id, loadingMarker)
            throw t
        }
    }

    private Map doRefreshJobStatus(
            final JobScmReference job,
            final String originalPath,
            String path,
            RevCommit previousImportCommit,
            Map loadingMarker
    ) {
        def jobstat = Collections.synchronizedMap([:])
        def latestCommit = lastCommitForPath(path)

        // log.debug(debugStatus(status))
        ImportSynchState synchState = importSynchStateForStatus(job, latestCommit, path, loadingMarker)

        if (originalPath && synchState == ImportSynchState.UNKNOWN) {
            // job was renamed but not file
            synchState = ImportSynchState.IMPORT_NEEDED
        } else if (job.scmImportMetadata?.commitId && !importTracker.wasRenamed(path)) {
            // check and track atomically, so a newer refresh can't install its own marker and
            // path in between and get clobbered by this slower, older one.
            // skipped when `path` is itself a known rename source (e.g. importSynchStateForStatus
            // just recorded one above, in this same call) - path is stale by definition then, and
            // (re-)tracking the job there would make ImportTracker.trackJobAtPath see a real move
            // away from the just-recorded rename target, clearing it as collateral damage
            ifCurrentRefresh(job.id, loadingMarker) {
                importTracker.trackJobAtPath(job, path)
            }
        }
        log.debug(
                "import job status: ${synchState} with meta ${job.scmImportMetadata}, " +
                        "version ${job.importVersion}/${job.version} commit ${latestCommit?.name}" +
                        " sourceID: ${job.sourceId}"
        )

        def ident = job.id + ':' + String.valueOf(job.version) + ':' + (latestCommit ? latestCommit.name : '')

        jobstat['ident'] = ident
        jobstat['id'] = job.id
        jobstat['version'] = job.version
        jobstat['synch'] = synchState
        jobstat['path'] = path
        jobstat['sourceId'] = job.sourceId
        if (previousImportCommit) {
            jobstat['commitId'] = previousImportCommit.name
            jobstat['commitMeta'] = GitUtil.metaForCommit(previousImportCommit)
        }
        log.debug("refreshJobStatus(${job.id}): ${jobstat}")

        //only publish if our LOADING placeholder is still current
        publishJobStatusIfCurrent(job.id, loadingMarker, jobstat)

        jobstat
    }

    private ImportSynchState importSynchStateForStatus(
            JobScmReference job,
            RevCommit commit,
            String path,
            Map loadingMarker
    ) {
        if (!isTrackedPath(path) || !commit) {
            // not tracked
            return ImportSynchState.UNKNOWN
        }
        if (job.scmImportMetadata && job.scmImportMetadata.commitId == commit.name) {
            if (job.importVersion == job.version) {
                return ImportSynchState.CLEAN
            } else {
                log.debug("job version differs, fall back to content diff")
                // serialize job and determine if there is a difference
                if (contentDiffers(job, commit, path)) {
                    return ImportSynchState.IMPORT_NEEDED
                } else {
                    return ImportSynchState.CLEAN
                }
            }
        } else {
            if (job.scmImportMetadata && job.scmImportMetadata.commitId &&
                    commit &&
                    (!job.scmImportMetadata.url || job.scmImportMetadata.url == config.url)) {
                // determine change between tracked commit ID and head commit, if available
                // i.e. detect if path was deleted
                def oldCommit = GitUtil.getCommit repo, job.scmImportMetadata.commitId
                if (oldCommit) {
                    def changes = GitUtil.listChanges(git, oldCommit.tree.name, commit.tree.name)
                    def pathChanges = changes.findAll { it.oldPath == path || it.newPath == path }
                    log.debug("Found changes for ${path}: " + pathChanges.collect { entry ->
                        "${entry.changeType} ${entry.oldPath}->${entry.newPath}"
                    }.join("\n")
                    )

                    String jobSerializerId = job?.sourceId !=null ? job.sourceId: job.id

                    def findNewPath = changes.find { it.changeType == DiffEntry.ChangeType.ADD && it.newPath && it.newPath.contains(jobSerializerId) }
                    def findOldPath = changes.find { it.changeType == DiffEntry.ChangeType.DELETE && it.oldPath && it.oldPath.contains(jobSerializerId) }

                    if (findNewPath && findOldPath) {
                        def oldPath = findOldPath.oldPath
                        def newPath = findNewPath.newPath
                        log.error("Rename detected from ${oldPath} to ${newPath}")
                        //only track if still current, so a concurrent delete's cleanup can't be
                        //undone by resurrecting a rename mapping here
                        ifCurrentRefresh(job.id, loadingMarker) {
                            this.importTracker.jobRenamed(job, oldPath, newPath)
                        }
                        return ImportSynchState.IMPORT_NEEDED
                    }

                    def found = pathChanges.find { it.oldPath == path }
                    if (found && found.changeType == DiffEntry.ChangeType.DELETE) {
                        return ImportSynchState.DELETE_NEEDED
                    } else if (found && found.changeType == DiffEntry.ChangeType.MODIFY) {
                        return ImportSynchState.IMPORT_NEEDED
                    } else if (found && found.changeType == DiffEntry.ChangeType.RENAME) {
                        log.error("Rename detected from ${found.oldPath} to ${found.newPath}")
                        return ImportSynchState.IMPORT_NEEDED
                    }
                }
            }
            // different commit was imported previously, or job has been modified
            return ImportSynchState.IMPORT_NEEDED
        }
    }

    boolean contentDiffers(final JobScmReference job, RevCommit commit, final String path) {
        def currentJob = new ByteArrayOutputStream()
        job.jobSerializer.serialize(
                path.endsWith('.xml') ? 'xml' : 'yaml',
                currentJob,
                config.importPreserve,
                config.importArchive ? job.sourceId : null
        )
        def id = lookupId(commit, path)
        if (!id) {
            return true
        }
        def diffCount = diffContent(null, currentJob.toByteArray(), getBytes(id))
        log.debug("diffContent: found ${diffCount} changes for ${path}")
        return diffCount > 0
    }

    @Override
    JobImportState getJobStatus(final JobScmReference job) {
        return getJobStatus(job, null)
    }

    @Override
    JobImportState getJobStatus(final JobScmReference job, String originalPath) {
        (JobImportState) asWriter { jobStatus(job, originalPath) }
    }

    protected JobImportState jobStatus(final JobScmReference job, String originalPath) {
        log.debug("getJobStatus(${job.id},${originalPath})")
        def path = getRelativePathForJob(job)
        if (null == originalPath) {
            originalPath = importTracker.originalValue(path)
        }
        def status = getCachedStatusIfValid(job, originalPath)
        if (!status) {
            status = refreshJobStatus(job, originalPath)
        }
        JobRenamed jobRenamed = null
        //the rename record is keyed by the rename's source path. Once the job is tracked at its new
        //path, `path` is the rename target, so also resolve the source - otherwise jobRenamed
        //disappears on the next status read, before the import it is needed for
        String renameSource = importTracker.wasRenamed(path) ? path : originalPath
        if (renameSource && importTracker.wasRenamed(renameSource)) {
            jobRenamed = new JobRenamedImp()
            jobRenamed.sourceId = job.sourceId
            jobRenamed.uuid = job.id
            jobRenamed.renamedPath = importTracker.renamedValue(renameSource)
        }
        return createJobImportStatus(status, jobActionsForStatus(status), jobRenamed)
    }

    @Override
    Boolean userHasAccessToKeyOrPassword(ScmOperationContext ctx) {
        return userHasAccessToCommonConfigKeyOrPassword(ctx)
    }

    List<Action> jobActionsForStatus(Map status) {
        if (status.synch == ImportSynchState.IMPORT_NEEDED || status.synch == ImportSynchState.DELETE_NEEDED) {
            [actions[ACTION_IMPORT_JOBS]]
        } else {
            []
        }
    }

    @Override
    JobImportState jobChanged(JobChangeEvent event, JobScmReference reference) {
        (JobImportState) asWriter { handleJobChanged(event, reference) }
    }

    protected JobImportState handleJobChanged(JobChangeEvent event, JobScmReference reference) {
        def path = getRelativePathForJob(event.originalJobReference)
        def newpath = relativePath(reference)
        if (!isTrackedPath(path) && !isTrackedPath(newpath)) {
            return null
        }

        log.debug("Job event (${event.eventType}), path: ${path}")
        switch (event.eventType) {
            case JobChangeEvent.JobChangeEventType.DELETE:
                //untrackJob, not untrackPath, to clear every forward mapping the job may hold; it runs under
                //the same status-map lock as the deletion record and ifCurrentRefresh, so a recreated job's
                //refresh cannot track its new path in between and then have this DELETE erase it
                synchronized (jobStateMap) {
                    jobStateMap.remove(reference.id)
                    markJobDeleted(reference.id)
                    importTracker.untrackJob(reference.id)
                }

                def status = [synch: ImportSynchState.IMPORT_NEEDED]
                return createJobImportStatus(status, jobActionsForStatus(status))
                break

            case JobChangeEvent.JobChangeEventType.MODIFY_RENAME:
                //invalidate any in-flight refresh's marker and apply the rename under the same
                //status-map lock ifCurrentRefresh uses: otherwise a refresh that already passed its
                //wasRenamed() check can re-track the old path afterwards, removing the new path and
                //the old->new rename record
                synchronized (jobStateMap) {
                    jobStateMap.remove(reference.id)
                    //a rename handler that began before the job was deleted must not re-add its mappings
                    if (!deletedSinceStart(reference.id)) {
                        importTracker.jobRenamed(reference, path, newpath)
                    }
                }

            // TODO:
            // case JobChangeEvent.JobChangeEventType.CREATE:
            // case JobChangeEvent.JobChangeEventType.MODIFY:
        }

        // def status = refreshJobStatus(reference, origPath)
        // return createJobImportStatus(status)
        null
    }

    @Override
    BasicInputView getInputViewForAction(final ScmOperationContext context, final String actionId) {
        return actions[actionId]?.getInputView(context, this)
    }

    @Override
    Action getSetupAction(ScmOperationContext context) {
        if (!config.shouldUseFilePattern()) {
            return actions[ACTION_INITIALIZE_TRACKING]
        } else {
            log.debug("SetupTracking: ${input} (true)")
            trackedItems = null
        }
        null
    }

    @Override
    List<Action> actionsAvailableForContext(ScmOperationContext context) {
        actionsAvailableForContext(context, null)
    }

    @Override
    List<Action> actionsAvailableForContext(ScmOperationContext context, ScmImportSynchState status) {
        if (context.frameworkProject) {
            // project-level actions
            if (!config.shouldUseFilePattern() && !trackedItems) {
                return [actions[ACTION_INITIALIZE_TRACKING]]
            } else {
                def avail = []
                if (!status) {
                    status = getStatusInternal(context, false)
                }

                if (status instanceof GitImportSynchState && status.loading) {
                    return null
                }

                if (status.state == ImportSynchState.REFRESH_NEEDED) {
                    avail << actions[ACTION_PULL]
                }
                if (status.state != ImportSynchState.CLEAN) {
                    avail << actions[ACTION_IMPORT_JOBS]
                }
                if (!config.shouldFetchAutomatically()) {
                    avail << actions[ACTION_FETCH]
                }
                return avail
            }
        }
        return null
    }

    @Override
    String getRelativePathForJob(final JobReference job) {
        importTracker.trackedPath(job.id)?:relativePath(job)
    }

    @Override
    ScmImportDiffResult getFileDiff(final JobScmReference job) {
        return getFileDiff(job, null)
    }

    @Override
    ScmImportDiffResult getFileDiff(final JobScmReference job, String originalPath) {
        def path = getRelativePathForJob(job)
        if (!originalPath) {
            originalPath = importTracker.originalValue(path)
        }
        path = originalPath ?: getRelativePathForJob(job)
        def temp = serializeTemp(job, config.format, config.importPreserve, config.importArchive)
        try {
            def latestCommit = lastCommitForPath(path)

            def id = latestCommit ? lookupId(latestCommit, path) : null

            if (importTracker.wasRenamed(path)) {
                def newPath = importTracker.renamedValue(path)
                id = latestCommit ? lookupId(latestCommit, newPath) : null
            }

            if (!latestCommit || !id) {
                return new GitDiffResult(newNotFound: true)
            }
            def bytes = getBytes(id)
            def baos = new ByteArrayOutputStream()
            def diffs = diffContent(baos, temp, bytes)

            def availableActions = diffs > 0 ? [actions[ACTION_IMPORT_JOBS]] : null
            return new GitDiffResult(
                    content: baos.toString(),
                    modified: diffs > 0,
                    incomingCommit: new GitScmCommit(GitUtil.metaForCommit(latestCommit)),
                    actions: availableActions
            )
        } finally {
            temp.delete()
        }
    }

    @Override
    List<ScmImportTrackedItem> getTrackedItemsForAction(final String actionId) {
        if (actionId == ACTION_INITIALIZE_TRACKING) {
            if (!trackedItems) {
                List<ScmImportTrackedItem> found = []

                // walk the repo files and look for possible candidates
                walkTreePaths('HEAD^{tree}') { TreeWalk walk ->
                    found << trackPath(walk.getPathString())
                }
                return found
            } else {
                // list
                return trackedItems.collect {
                    trackPath(it, false, importTracker.trackedJob(it))
                }
            }
        } else if (actionId in [ACTION_IMPORT_ALL, ACTION_IMPORT_JOBS]) {
            List<ScmImportTrackedItem> found = []
            Map<String, Map> jobStateSnapshot = snapshotJobStateMap()

            //files to delete
            jobStateSnapshot.each {job->
                String status = job.getValue()?.get("synch")
                if (status?.equalsIgnoreCase('DELETE_NEEDED')) {
                    found << trackPath(
                        job.getValue().get("path").toString(),
                        true,
                        job.key.toString(),
                        true
                    )
                }
            }

            //job id by path, resolved once instead of scanning the snapshot per repo file
            Map<String, String> jobIdByPath = [:]
            jobStateSnapshot.each { k, v -> if (v?.path) jobIdByPath.putIfAbsent(v.path.toString(), k) }

            // walk the repo files and look for possible candidates
            walkTreePaths('HEAD^{tree}', true) { TreeWalk walk ->
                found << trackPath(
                        walk.getPathString(),
                        trackedItemNeedsImport(walk.getPathString()),
                        importTracker.trackedJob(walk.getPathString()) ?:
                                jobIdByPath[walk.getPathString()] //get job id from jobStateMap if importTracker is empty
                )
            }
            return found
        }
        null
    }

    /**
     * Return true if the path last imported commit does not match the latest commit
     * @param path
     * @return true if changes need to be imported
     */
    private boolean trackedItemNeedsImport(String path) {
        def commit = lastCommitForPath(path)
        // if no commit can be found for the path, treat it as needing import rather than throwing
        commit == null || commit.name != importTracker.trackedCommit(path)
    }

    ScmImportTrackedItem trackPath(final String path, final boolean selected = false, String jobId = null, final boolean deleted = false) {
        ScmImportTrackedItemBuilder.builder().
                id(path).
                iconName('glyphicon-file').
                selected(selected).
                jobId(jobId).
                deleted(deleted).
                build()
    }

    void walkTreePaths(String ref, boolean useFilter = false, Closure callback) {
        ObjectId head = repo.resolve ref
        if (!head) {
            return
        }
        def tree = new TreeWalk(repo)
        try {
            tree.addTree(head)
            tree.setRecursive(true)
            if (useFilter) {
                if (config.shouldUseFilePattern()) {
                    tree.setFilter(PathRegexFilter.create(config.filePattern))
                } else if (trackedItems) {
                    tree.setFilter(PathFilterGroup.createFromStrings(trackedItems))
                }
            }

            while (tree.next()) {
                callback(tree)
            }
        } finally {
            tree.close()
        }
    }

    boolean isTrackedPath(final String path) {
        return trackedItems?.contains(path) || config.shouldUseFilePattern() && config.filePattern && path.matches(config.filePattern)
    }

    /**
     * Remove node-local state for jobs that no longer exist in Rundeck.
     *
     * @param currentJobIds current Rundeck job IDs for the project
     */
    @Override
    void reconcileJobState(Set<String> currentJobIds) {
        Set<String> authoritativeJobIds = currentJobIds ?: Collections.emptySet()
        Set<String> cachedJobIds = new HashSet<>(snapshotJobStateMap().keySet())
        cachedJobIds.addAll(importTracker.trackedJobIdSet())
        cachedJobIds.removeAll(authoritativeJobIds)
        cachedJobIds.each { String jobId ->
            jobStateMap.remove(jobId)
            importTracker.untrackJob(jobId)
        }
    }


    Map clusterFixJobs(ScmOperationContext context, List<JobScmReference> jobs, Map<String,String> originalPaths){
        //registered from entry, through the fetch, so a job deleted while it runs is stale for its refresh
        (Map) asWriter { clusterFixJobsRegistered(context, jobs, originalPaths) }
    }

    protected Map clusterFixJobsRegistered(ScmOperationContext context, List<JobScmReference> jobs, Map<String,String> originalPaths){
        //force fetch
        fetchFromRemote(context)

        def bstat = BranchTrackingStatus.of(repo, branch)
        PullResult pullResult = null
        if (bstat && bstat.behindCount > 0) {
            try {
                pullResult = gitPull(context)
            } catch (Exception e) {
                if (!causedBy(e, TransportException)) {
                    throw e
                }
                log.warn("skipping automatic fix jobs between cluster on https configuration issue")
            }
        }
        refreshEachJob(jobs) { job -> refreshJobStatus(job, originalPaths?.get(job.id)) }
        return (pullResult != null)? [updated:true]:[:]
    }

    @Override
    void initJobsStatus(List<JobScmReference> jobs) {
        bulkStatusLoading = true
        bulkStatusLoadingJobs = jobs
        beginBulkWrite()
        try {
            asBulkWriter {
                jobs.each { job ->
                    initializeJobStatusIfAbsent(job.id, initJobStatus(job))
                }
            }
        } catch (Throwable t) {
            //don't leave the project stuck LOADING forever if the bulk sequence never reaches
            //its matching refreshJobsStatus() call
            bulkStatusLoading = false
            //release the job-list reference (holds LazySerializer->ScheduledExecution refs) so
            //it doesn't outlive this failed bulk load
            bulkStatusLoadingJobs = null
            endBulkWrite()
            throw t
        }
    }

    private Map initJobStatus(final JobScmReference job) {
        def jobstat = new RefreshPlaceholder()
        jobstat['synch'] = SynchState.LOADING
        jobstat['id'] = job.id
        jobstat['version'] = job.version
        return jobstat
    }

    @Override
    void refreshJobsStatus(List<JobScmReference> jobs) {
        //only the bulk sequence's own matching call shares the registration taken by initJobsStatus
        if (jobs.is(bulkStatusLoadingJobs)) {
            asBulkWriter { refreshJobsStatusRegistered(jobs) }
        } else {
            asWriter { refreshJobsStatusRegistered(jobs) }
        }
    }

    protected void refreshJobsStatusRegistered(List<JobScmReference> jobs) {
        //only the exact list initJobsStatus() just saw is the bulk sequence's own matching call -
        //an unrelated call (e.g. ImportJobs.performAction, for a different job subset) must not
        //clear bulkStatusLoading early
        boolean isBulkLoad = jobs.is(bulkStatusLoadingJobs)
        try {
            refreshEachJob(jobs) { job -> refreshJobStatus(job, null) }
        } finally {
            if (isBulkLoad) {
                bulkStatusLoading = false
                //release the job-list reference (holds LazySerializer->ScheduledExecution refs)
                //now that the bulk load it was tracking is done
                bulkStatusLoadingJobs = null
                endBulkWrite()
            }
        }
    }
}
