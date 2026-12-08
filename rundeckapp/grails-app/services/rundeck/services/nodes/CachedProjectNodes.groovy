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

import java.util.function.BiConsumer
import java.util.function.Supplier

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
     * Called with the node set and the source errors of that load (null if they could not be captured) after
     * every reload, on the loading thread, whether the reload came from the cache refresh or from an uncached
     * {@link #getNodeSet()} call. Optional.
     */
    BiConsumer<INodeSet, Map<String, Throwable>> onLoad

    List<ReadableProjectNodes> getResourceModelSources() {
        nodeSupport.resourceModelSources
    }
    @Override
    INodeSet getNodeSet() {
        return doCache?nodes:reloadNodeSet()
    }

    /**
     * Reload the node set and run {@link #onLoad}.
     */
    INodeSet reloadNodeSet() {
        def capture = ProjectNodeSupport.captureLoadErrors({ source.getNodes() } as Supplier<INodeSet>)
        //keep this load's result in a local: with caching off, overlapping loads share the nodes field
        INodeSet loaded = capture.result()
        nodes = loaded
        //a load that left the calling thread cannot be captured, and the shared errors may belong to another load:
        //report unknown (null) instead of guessing
        Map<String, Throwable> errors = capture.observed() ? capture.errors() : null
        onLoad?.accept(loaded, errors)
        loaded
    }
}
