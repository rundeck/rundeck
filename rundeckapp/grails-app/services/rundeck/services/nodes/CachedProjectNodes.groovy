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

package rundeck.services.nodes

import com.dtolabs.rundeck.core.common.INodeSet
import com.dtolabs.rundeck.core.common.IProjectNodes
import com.dtolabs.rundeck.core.common.ProjectNodeSupport
import com.dtolabs.rundeck.core.resources.ResourceModelSource

/**
 * Created by greg on 1/15/16.
 */
class CachedProjectNodes implements IProjectNodes {
    @Delegate
    ProjectNodeSupport nodeSupport
    ResourceModelSource source
    INodeSet nodes
    boolean doCache
    Date cacheTime
    /**
     * True while the first load runs in the background, so the cache does not start a refresh before it finishes
     */
    volatile boolean loading
    /**
     * When the background first load finished, used for the cache delay instead of cacheTime if set
     */
    volatile Date loadedTime
    /**
     * Called with the node set after every reload, whether the reload came from the cache refresh or from an
     * uncached {@link #getNodeSet()} call. Optional.
     */
    Closure onLoad

    List<ReadableProjectNodes> getResourceModelSources() {
        nodeSupport.resourceModelSources
    }
    @Override
    INodeSet getNodeSet() {
        return doCache?nodes:reloadNodeSet()
    }

    /**
     * Reload the node set and run {@link #onLoad}. Serialized, because {@link ProjectNodeSupport} keeps one shared
     * source-error map that every load clears and refills: overlapping uncached reloads would otherwise let
     * {@code onLoad} read another load's errors (hiding a failure) or lose its own.
     * Cost: uncached reloads of one project run one at a time.
     */
    synchronized INodeSet reloadNodeSet() {
        nodes = source.getNodes()
        onLoad?.call(nodes)
        nodes
    }
}
