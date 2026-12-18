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

import com.dtolabs.rundeck.plugins.scm.JobScmReference

/**
 * Internal tracker for matching repo paths with imported jobs and commits
 */
class ImportTracker {
    RenameTracker<String> renamedTrackedItems = new RenameTracker<>()

    private Map<String, String> trackedCommits = Collections.synchronizedMap([:])
    private Map<String, String> trackedJobIds = Collections.synchronizedMap([:])
    /**
     * job ID -> path
     */
    private Map<String, String> trackedPathsMap = Collections.synchronizedMap([:])
    /**
     * job ID -> every path in {@link #trackedJobIds} that maps to it (a prior rename can leave a
     * job forward-mapped at more than one), so {@link #untrackJobPaths} never has to scan all
     * tracked jobs. Only mutated through {@link #putForward} and {@link #removeForward}, under this
     * tracker's lock.
     */
    private final Map<String, Set<String>> forwardPathsByJob = new HashMap<>()
    /**
     * Job IDs whose reverse mapping was just cleared by a different job claiming their path,
     * so they may still hold another forward mapping elsewhere that needs cleanup next time
     * they're tracked again. Lets trackJobAtPath tell that case apart from ordinary first-time
     * registration (also previousPath == null) without scanning trackedJobIds on every call.
     */
    private final Set<String> orphanedJobIds = new HashSet<>()

    /**
     * Return a stable snapshot of all tracked repository paths.
     *
     * <p>Iterates under this tracker's own lock - synchronizedMap's key-set views aren't
     * iteration-safe, and every external access to these maps goes through this class's own
     * synchronized methods, so that single lock is sufficient.
     *
     * @return tracked repository paths
     */
    public Set<String> trackedPaths() {
        synchronized (this) {
            Set<String> result = new LinkedHashSet<>(trackedCommits.keySet())
            result.addAll(trackedJobIds.keySet())
            return result
        }
    }
    /**
     * Return true if the path has not been imported
     * @param path
     * @return true if path is not imported
     */
    boolean trackedItemIsUnknown(String path) {
        !trackedCommit(path) && !wasRenamed(path)
    }

    boolean wasRenamed(String path) {
        renamedTrackedItems.wasRenamed(path)
    }

    String renamedValue(String path) {
        renamedTrackedItems.renamedValue(path)
    }

    String originalValue(String path) {
        renamedTrackedItems.originalValue(path)
    }

    void jobRenamed(JobScmReference job, String oldpath, String newpath) {
        synchronized (this) {
            if (oldpath == newpath) {
                def originalPath = originalValue(newpath)
                if (originalPath) {
                    renamedTrackedItems.trackItem(originalPath, originalPath)
                    untrackPath(originalPath)
                }
            } else {
                //forward mappings only - trackItem() below needs the rename chain intact to detect a revert
                untrackJobPaths(job.id)
                trackJobAtPath(job, newpath)
                renamedTrackedItems.trackItem(oldpath, newpath)
            }
        }
    }

    void trackJobAtPath(JobScmReference job, String path) {
        synchronized (this) {
            def previousJobId = trackedJobIds[path]
            if (previousJobId != null && previousJobId != job.id) {
                //path claimed by a different job: clear its stale reverse and rename mappings,
                //and flag it, since it may still hold another forward mapping elsewhere
                trackedPathsMap.remove(previousJobId, path)
                renamedTrackedItems.untrack(path)
                orphanedJobIds.add(previousJobId)
            }
            def previousPath = trackedPathsMap[job.id]
            //consume this job's own orphan flag (if any) regardless of the outcome below, so a
            //later call for the same job doesn't re-trigger the scan on stale information
            boolean wasOrphaned = orphanedJobIds.remove(job.id)
            if (previousPath != path && (wasOrphaned || previousPath != null)) {
                //direct move (e.g. path-template change, or reverting to a path this job was
                //previously renamed from) bypassing jobRenamed, or cleaning up after a prior
                //orphaning (see above): clear every forward mapping the job holds, not just
                //previousPath, since a prior rename can leave two. The orphan-flag check (rather
                //than previousPath == null alone) is what lets ordinary first-time registration
                //skip this scan - previousPath == null doesn't by itself distinguish the two.
                //
                //previously also skipped when `renamedTrackedItems.originalValue(previousPath) ==
                //path` (i.e. path and previousPath are opposite ends of a known rename) on the
                //theory that nothing needed cleaning up then - wrong: that's exactly the case where
                //a direct move back to `path` (bypassing jobRenamed) must still drop the stale
                //forward mapping at previousPath, or it lingers forever as a phantom DELETE_NEEDED.
                untrackJobPaths(job.id).each { String stalePath ->
                    renamedTrackedItems.untrack(stalePath)
                }
            }
            trackedCommits[path] = job.scmImportMetadata?.commitId
            putForward(path, job.id)
            trackedPathsMap[job.id] = path
        }
    }

    /**
     * Stop tracking a repository path and its reverse job-to-path mapping.
     *
     * @param path repository path
     * @return job ID previously associated with the path
     */
    String untrackPath(String path) {
        synchronized (this) {
            trackedCommits.remove(path)
            String jobId = removeForward(path)
            if (jobId) {
                trackedPathsMap.remove(jobId)
            }
            jobId
        }
    }

    /**
     * Stop tracking a job when only its ID is available.
     *
     * @param jobId Rundeck job ID
     * @return repository path previously associated with the job
     */
    String untrackJob(String jobId) {
        synchronized (this) {
            Set<String> pathsToRemove = untrackJobPaths(jobId)
            pathsToRemove.each { String path ->
                //clear any rename mapping too, or wasRenamed() keeps reporting true for a dead job
                renamedTrackedItems.untrack(path)
            }
            //the job is gone, so any pending orphan flag for it would never be consumed otherwise
            orphanedJobIds.remove(jobId)
            pathsToRemove ? pathsToRemove.iterator().next() : null
        }
    }

    /**
     * Remove every forward mapping for a job, without touching rename tracking (used by
     * {@link #jobRenamed}, which needs the rename chain left intact).
     *
     * @param jobId Rundeck job ID
     * @return paths that were forward-mapped to this job, canonical path first
     */
    private Set<String> untrackJobPaths(String jobId) {
        synchronized (this) {
            String canonicalPath = trackedPathsMap.remove(jobId)
            Set<String> pathsToRemove = new LinkedHashSet<>()
            if (canonicalPath) {
                pathsToRemove.add(canonicalPath)
            }
            Set<String> forward = forwardPathsByJob.get(jobId)
            if (forward) {
                pathsToRemove.addAll(forward)
            }
            pathsToRemove.each { String path ->
                trackedCommits.remove(path)
                removeForward(path)
            }
            pathsToRemove
        }
    }

    /**
     * Map a path forward to a job, keeping {@link #forwardPathsByJob} in step. Caller holds the lock.
     */
    private void putForward(String path, String jobId) {
        String previous = trackedJobIds.put(path, jobId)
        if (previous != null && previous != jobId) {
            dropForwardIndex(previous, path)
        }
        forwardPathsByJob.computeIfAbsent(jobId) { new LinkedHashSet<String>() }.add(path)
    }

    /**
     * Remove a path's forward mapping, keeping {@link #forwardPathsByJob} in step. Caller holds the lock.
     *
     * @return the job ID the path was mapped to, or null
     */
    private String removeForward(String path) {
        String jobId = trackedJobIds.remove(path)
        if (jobId != null) {
            dropForwardIndex(jobId, path)
        }
        jobId
    }

    private void dropForwardIndex(String jobId, String path) {
        Set<String> forward = forwardPathsByJob.get(jobId)
        if (forward != null) {
            forward.remove(path)
            if (forward.isEmpty()) {
                forwardPathsByJob.remove(jobId)
                //an orphan flag only matters while the job still holds a forward mapping to clean
                //up; with none left it would never be consumed, so a job that was replaced at its
                //only path and never tracked again would stay in orphanedJobIds forever
                orphanedJobIds.remove(jobId)
            }
        }
    }

    /**
     * Return a stable snapshot of all tracked job IDs.
     *
     * @return tracked job IDs
     */
    Set<String> trackedJobIdSet() {
        synchronized (this) {
            Set<String> result = new HashSet<>(trackedPathsMap.keySet())
            result.addAll(trackedJobIds.values())
            result
        }
    }

    String trackedCommit(String path) {
        synchronized (this) {
            trackedCommits[path]
        }
    }

    String trackedJob(String path) {
        synchronized (this) {
            trackedJobIds[path]
        }
    }

    String trackedPath(String jobId) {
        synchronized (this) {
            trackedPathsMap[jobId]
        }
    }

    Map<String, String> trackedDetail(String path) {
        synchronized (this) {
            [id: trackedJobIds[path], commitId: trackedCommits[path]]
        }
    }

    @Override
    public String toString() {
        synchronized (this) {
            return "ImportTracker{" +
                    "renamedTrackedItems=" + renamedTrackedItems +
                    ", trackedCommits=" + trackedCommits +
                    ", trackedJobIds=" + trackedJobIds +
                    ", trackedPathsMap=" + trackedPathsMap +
                    ", orphanedJobIds=" + orphanedJobIds +
                    '}'
        }
    }
}
