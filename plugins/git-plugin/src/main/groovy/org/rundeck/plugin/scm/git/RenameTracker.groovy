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

/**
 * Created by greg on 10/2/15.
 */
class RenameTracker<A> {
    /**
     * old path -> new path, tracks renamed jobs
     */
    Map<A, A> renamedTrackedItems = Collections.synchronizedMap([:])

    /**
     * new path -> old path, the inverse of {@link #renamedTrackedItems}, so {@link #originalValue}
     * and {@link #untrack} never scan every rename record. Only mutated through {@link #put} and
     * {@link #remove}, under the {@link #renamedTrackedItems} monitor.
     */
    private final Map<A, A> originalsByRenamed = new HashMap<>()

    /** Record oldval -> newval, keeping the inverse index in step. Caller holds the monitor. */
    private void put(A oldval, A newval) {
        remove(oldval)
        renamedTrackedItems[oldval] = newval
        originalsByRenamed[newval] = oldval
    }

    /** Drop the record keyed by oldval, keeping the inverse index in step. Caller holds the monitor. */
    private void remove(A oldval) {
        A newval = renamedTrackedItems.remove(oldval)
        if (newval != null && originalsByRenamed[newval] == oldval) {
            originalsByRenamed.remove(newval)
        }
    }

    /**
     * @param oldpath
     * @return renamed path if present or null
     */
    A renamedValue(A oldpath) {
        renamedTrackedItems[oldpath]
    }
    /**
     * @param newval
     * @return original value for renamed item, or null
     */
    A originalValue(A newval) {
        synchronized (renamedTrackedItems) {
            originalsByRenamed[newval]
        }
    }

    boolean wasRenamed(A oldval) {
        renamedValue(oldval) != null
    }

    /**
     * Stop tracking any rename mapping where the given path is either the old or new name.
     *
     * @param path path no longer tracked (e.g. because it was deleted)
     */
    void untrack(A path) {
        synchronized (renamedTrackedItems) {
            remove(path)
            A original = originalsByRenamed[path]
            if (original != null) {
                remove(original)
            }
        }
    }

    /**
     * Item was renamed, will remove the mapping if it was a revert
     * @param oldval old
     * @param newval new
     */
    void trackItem(A oldval, A newval) {
        synchronized (renamedTrackedItems) {
            if (oldval == newval) {
                //ignore
                remove(oldval)
                return
            }
            if (renamedTrackedItems[newval] == oldval) {
                //reverted name change
                remove(newval)
                return
            }
            //collapse a rename chain to origin -> newval, so links don't accumulate
            def origin = originalValue(oldval)
            if (origin != null) {
                remove(oldval)
                put(origin, newval)
            } else {
                put(oldval, newval)
            }
        }
    }

    @Override
    public String toString() {
        return "RenameTracker{" +
                "renamedTrackedItems=" + renamedTrackedItems +
                '}'
    }
}
