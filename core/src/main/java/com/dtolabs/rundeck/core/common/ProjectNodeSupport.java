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

package com.dtolabs.rundeck.core.common;

import com.dtolabs.rundeck.core.execution.service.ExecutionServiceException;
import com.dtolabs.rundeck.core.plugins.*;
import com.dtolabs.rundeck.core.resources.*;
import com.dtolabs.rundeck.core.resources.format.*;
import com.dtolabs.rundeck.plugins.ServiceNameConstants;
import lombok.Data;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Manage node source loading for a project
 */
public class ProjectNodeSupport implements IProjectNodes, Closeable {
    private static final Logger logger                                  = LoggerFactory.getLogger(ProjectNodeSupport.class);
    public static final  String PROJECT_RESOURCES_URL_PROPERTY          = "project.resources.url";
    public static final  String PROJECT_RESOURCES_FILE_PROPERTY         = "project.resources.file";
    public static final  String RESOURCES_SOURCE_PROP_PREFIX            = "resources.source";
    public static final  String NODE_ENHANCER_PROP_PREFIX               = "nodes.plugin";
    public static final  String PROJECT_RESOURCES_MERGE_NODE_ATTRIBUTES = "project.resources.mergeNodeAttributes";
    /**
     * Project property: number of node sources queried concurrently. The default of 1 (or less) queries sources
     * serially. Limited by {@link #MAX_LOAD_THREADS}.
     */
    public static final  String PROJECT_RESOURCES_LOAD_THREADS          = "project.resources.loadThreads";
    private static final int    DEFAULT_LOAD_THREADS                    = 1;
    /**
     * Upper bound on parallel node source queries running at once for a project
     */
    public static final  int    MAX_LOAD_THREADS                        = 20;
    /**
     * Node source query pool per project, so a slow project does not hold threads another project needs. Idle
     * threads time out.
     * <p>
     * Known limitation: a load that races a project delete can re-add that project's pool. The pool then stays in
     * the map as an idle executor with no threads. Remove pools after their last load if this ever matters.
     */
    private static final ConcurrentMap<String, ThreadPoolExecutor> LOAD_POOLS = new ConcurrentHashMap<>();
    /**
     * Set while a pool thread queries a source, so a node load started from that query can be detected
     */
    private static final ThreadLocal<Boolean> IN_SOURCE_QUERY = ThreadLocal.withInitial(() -> false);

    /**
     * Set by querySource on the thread that queries a source. StoreExceptionHandler records a failure caught by a
     * caching source here, so the query can tell it returned cached nodes. Per thread and per query, so concurrent
     * loads do not see each other's failures.
     */
    private static final ThreadLocal<AtomicReference<Throwable>> CACHE_FAILURE = new ThreadLocal<>();

    /**
     * Set only while {@link #captureLoadErrors} runs on this thread, and always removed afterwards, so a load that
     * nobody captures leaves nothing behind on a pooled thread.
     */
    private static final ThreadLocal<ErrorSink> LOAD_ERRORS_SINK = new ThreadLocal<>();

    /**
     * Collects the errors of the {@link #getNodeSet()} that runs inside a capture, and whether one ran at all.
     */
    private static final class ErrorSink {
        final Map<String, Throwable> errors = new HashMap<>();
        boolean observed;
    }

    /**
     * Outcome of {@link #captureLoadErrors}.
     *
     * @param result   what the load returned
     * @param errors   source errors by source id of the observed load; empty if none was observed
     * @param observed true if a {@link #getNodeSet()} ran on the capturing thread. False means the load went through
     *                 another thread or never reached this class, so {@code errors} says nothing about its health and
     *                 must not be read as "no errors".
     * @param <T>      load result type
     */
    public record LoadCapture<T>(T result, Map<String, Throwable> errors, boolean observed) {
    }

    private IRundeckProjectConfig                                                  projectConfig;
    private final Map<String, Throwable>                                           nodesSourceExceptions;
    /**
     * Source initialization failures, kept until sources are reloaded since failed sources are not retried. Every
     * load reports them through {@link #captureLoadErrors}; {@link #getResourceModelSourceExceptionsMap()} shows
     * them only after the load that opened the sources, as before.
     */
    private final Map<String, Exception> nodesSourceInitExceptions = new HashMap<>(); // guarded by itself
    /** True from opening sources until the next load publishes their init failures to the shared errors. */
    private boolean initFailuresUnpublished;
    private long                                                                   nodesSourcesLastReload = -1L;
    private List<LoadedResourceModelSource>                                        nodesSourceList;
    /**
     * Closeables for releasing plugin loaders when sources are disposed
     */
    private Set<Closeable>
                                                                                   nodeSourceReferences   =
        new HashSet<>();
    private ResourceFormatGeneratorService                                         resourceFormatGeneratorService;
    private ResourceModelSourceService                                             resourceModelSourceService;
    private NodeSourceLoader     nodeSourceLoader;
    private boolean                                                                sourcesOpened;
    private File varDir;

    /**
     * @param projectConfig
     * @param resourceFormatGeneratorService
     * @param nodeSourceLoader model source provider
     */
    public ProjectNodeSupport(
            final File varDir,
            final IRundeckProjectConfig projectConfig,
            final ResourceFormatGeneratorService resourceFormatGeneratorService,
            final ResourceModelSourceService resourceModelSourceService,
            final NodeSourceLoader nodeSourceLoader
    )
    {
        this.varDir = varDir;
        this.projectConfig = projectConfig;
        this.resourceFormatGeneratorService = resourceFormatGeneratorService;
        this.resourceModelSourceService = resourceModelSourceService;
        this.nodeSourceLoader = nodeSourceLoader;
        this.nodesSourceExceptions = Collections.synchronizedMap(new HashMap<>());
    }
    /**
     * @param projectConfig
     * @param resourceFormatGeneratorService
     * @deprecated use {@link #ProjectNodeSupport(File, IRundeckProjectConfig, ResourceFormatGeneratorService, ResourceModelSourceService, NodeSourceLoader)}
     */
    @Deprecated
    public ProjectNodeSupport(
        final File varDir,
        final IRundeckProjectConfig projectConfig,
        final ResourceFormatGeneratorService resourceFormatGeneratorService,
        final ResourceModelSourceService resourceModelSourceService
    ) {
        this.varDir = varDir;
        this.projectConfig = projectConfig;
        this.resourceFormatGeneratorService = resourceFormatGeneratorService;
        this.resourceModelSourceService = resourceModelSourceService;
        this.nodesSourceExceptions = Collections.synchronizedMap(new HashMap<>());
    }

    //TODO: add flag to ResourceModelSource that allows disabling local file cache
    private static Set<String> uncachedResourceTypes = new HashSet<>();

    static {
        uncachedResourceTypes.add("file");
        uncachedResourceTypes.add("directory");
    }

    private boolean shouldCacheForType(String type) {
        return !uncachedResourceTypes.contains(type);
    }
    /**
     * Create a {@link NodeSetMerge} based on project configuration, it defaults to merge all node attributes unless "project.resources.mergeNodeAttributes" is false
     *
     * @return a NodeSetMerge
     */
    private NodeSetMerge getNodeSetMerge() {
        if (projectConfig.hasProperty(PROJECT_RESOURCES_MERGE_NODE_ATTRIBUTES) && "false".equals(
                projectConfig.getProperty
                        (PROJECT_RESOURCES_MERGE_NODE_ATTRIBUTES))) {
            return new AdditiveListNodeSet();
        }
        return new MergedAttributesNodeSet();
    }

    /**
     * Returns the set of nodes for the project. Sources can be queried in parallel (see
     * {@link #PROJECT_RESOURCES_LOAD_THREADS}), but results are always merged in source order so attribute
     * merging behaves the same as a serial load.
     *
     * @return an instance of {@link INodeSet}
     */
    @Override
    public INodeSet getNodeSet() {
        final NodeSetMerge list = getNodeSetMerge();
        Map<String, Throwable> exceptions = new HashMap<>();

        //resolve sources first: a config change reloads them and resets the init failures
        final SourceSnapshot snapshot = snapshotSources();
        final List<LoadedResourceModelSource> sources = snapshot.sources();
        querySources(sources, (i, result) -> {
            //configured source index: sources that failed to initialize are not in the list
            final LoadedResourceModelSource source = sources.get(i);
            final int index = source.getIndex();
            ResourceModelSourceException error = result.error();
            if (result.nodes() != null) {
                try {
                    list.addNodeSet(result.nodes());
                } catch (RuntimeException e) {
                    logger.error("Cannot merge nodes from [{}]: {}", source, e.getMessage());
                    logger.debug("Cannot merge nodes from [{}]: {}", source, e.getMessage(), e);
                    error = new ResourceModelSourceException(e.getMessage(), e);
                }
            }
            if (error != null) {
                exceptions.put(index + ".source", error);
            } else if (result.cacheFailure() != null) {
                //a caching source failed and returned cached nodes: the nodes may be stale, so report it
                exceptions.put(index + ".source", result.cacheFailure());
            }
        });
        //the init failures of the source list this load queried, not of a list a concurrent reload may have replaced
        final Map<String, Throwable> loadErrors = new HashMap<>(snapshot.initFailures());
        loadErrors.putAll(exceptions);
        final Map<String, Throwable> shared =
                new HashMap<>(snapshot.publishInitFailures() ? snapshot.initFailures() : Map.of());
        shared.putAll(exceptions);
        //replace the shared errors in one step, so a concurrent reader sees the previous or the new load's errors,
        //never an empty map in between
        synchronized (nodesSourceExceptions) {
            nodesSourceExceptions.clear();
            nodesSourceExceptions.putAll(shared);
        }
        final ErrorSink sink = LOAD_ERRORS_SINK.get();
        if (sink != null) {
            sink.errors.clear();
            sink.errors.putAll(loadErrors);
            sink.observed = true;
        }
        return list;

    }

    /**
     * Runs a load on the calling thread and returns the source errors of its {@link #getNodeSet()}: sources that
     * failed to initialize, failed to load, or fell back to cached nodes. Unlike
     * {@link #getResourceModelSourceExceptionsMap()}, the result is not affected by loads running on other threads.
     * Check {@link LoadCapture#observed()}: if the load handed its work to another thread, nothing is captured.
     * Nothing is stored on the thread after the call, whether or not the load fails.
     *
     * @param load the load, which calls {@link #getNodeSet()} on this thread, possibly through wrappers
     * @param <T>  load result type
     * @return the load result with the captured errors
     */
    public static <T> LoadCapture<T> captureLoadErrors(final Supplier<T> load) {
        final ErrorSink sink = new ErrorSink();
        final ErrorSink enclosing = LOAD_ERRORS_SINK.get();
        LOAD_ERRORS_SINK.set(sink);
        try {
            final T result = load.get();
            return new LoadCapture<>(result, new HashMap<>(sink.errors), sink.observed);
        } finally {
            if (enclosing == null) {
                LOAD_ERRORS_SINK.remove();
            } else {
                LOAD_ERRORS_SINK.set(enclosing);
            }
        }
    }

    /**
     * Result of querying a single node source
     */
    private record SourceResult(INodeSet nodes, ResourceModelSourceException error, Throwable cacheFailure) {
    }

    /**
     * @return number of threads used to query node sources, from {@link #PROJECT_RESOURCES_LOAD_THREADS}
     */
    private int getLoadThreads() {
        final String raw = projectConfig.getProperty(PROJECT_RESOURCES_LOAD_THREADS);
        final String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return DEFAULT_LOAD_THREADS;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            logger.warn("Invalid value for " + PROJECT_RESOURCES_LOAD_THREADS + ", using default: " + e.getMessage());
            return DEFAULT_LOAD_THREADS;
        }
    }

    /**
     * Create the node source query pool for a project: {@link #MAX_LOAD_THREADS} daemon threads that time out when
     * idle and do not inherit inheritable thread-local values.
     *
     * @param project project name
     *
     * @return new pool
     */
    private static ThreadPoolExecutor createLoadPool(final String project) {
        final AtomicInteger count = new AtomicInteger();
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
                MAX_LOAD_THREADS,
                MAX_LOAD_THREADS,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    //no inherited thread-local values: a worker outlives the load that created it, so it must not keep
                    //that load's thread-bound state, such as an execution's output streams
                    Thread t = new Thread(
                            null,
                            r,
                            "ProjectNodeSupport-load-" + project + "-" + count.incrementAndGet(),
                            0,
                            false
                    );
                    t.setDaemon(true);
                    return t;
                }
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * Stop and discard the node source query pool of a deleted project
     *
     * @param project project name
     */
    public static void removeLoadPool(final String project) {
        final ThreadPoolExecutor pool = LOAD_POOLS.remove(project);
        if (pool != null) {
            //cancel queued tasks, so a load waiting on one fails instead of blocking forever
            pool.shutdownNow().forEach(task -> ((Future<?>) task).cancel(true));
        }
    }

    /**
     * Query all sources, in parallel if more than one thread is configured, and pass each result to the consumer in
     * source order. Sources are submitted in a sliding window of the configured size, read in order, so at most that
     * many results are held at once even when an early source is slow. Parallel loads use the project's own pool;
     * serial loads run on the calling thread and do not use a pool. A load started from a node
     * source query on a pool thread (a source that loads another project's nodes) runs serially, so it never waits
     * for the pool it is running on.
     *
     * @param sources  sources to query
     * @param consumer receives the source index and its result, in source order, on the calling thread
     */
    private void querySources(
            final List<LoadedResourceModelSource> sources,
            final BiConsumer<Integer, SourceResult> consumer
    )
    {
        final int total = sources.size();
        final int threads = Math.min(Math.min(getLoadThreads(), MAX_LOAD_THREADS), total);
        if (threads <= 1 || IN_SOURCE_QUERY.get()) {
            for (int i = 0; i < total; i++) {
                consumer.accept(i, querySource(sources.get(i)));
            }
            return;
        }
        final ThreadPoolExecutor pool = LOAD_POOLS.computeIfAbsent(
                projectConfig.getName(),
                ProjectNodeSupport::createLoadPool
        );
        //each task runs with the loading thread's context classloader, as a serial load would, whichever load
        //created the pool thread
        final ClassLoader loader = Thread.currentThread().getContextClassLoader();
        final Deque<Future<SourceResult>> window = new ArrayDeque<>();
        int next = 0;
        int consumed = 0;
        try {
            while (consumed < total) {
                while (next < total && window.size() < threads) {
                    final LoadedResourceModelSource source = sources.get(next++);
                    window.add(pool.submit(() -> querySourceWithLoader(source, loader)));
                }
                consumer.accept(consumed, awaitResult(window.peek(), pool));
                window.poll();
                consumed++;
            }
        } catch (InterruptedException | CancellationException | RejectedExecutionException | ExecutionException e) {
            //interrupted, or the project's pool was stopped because the project was deleted (querySource catches
            //Throwable, so ExecutionException is not expected)
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            //report the failure for sources not yet consumed. Intended: the load returns the nodes merged so far,
            //like any load with failed sources, and the node cache keeps that partial set until its next refresh
            final SourceResult failed = new SourceResult(
                    null,
                    new ResourceModelSourceException("Failed loading nodes: " + e, e),
                    null
            );
            while (consumed < total) {
                consumer.accept(consumed++, failed);
            }
        } finally {
            //no-op for completed tasks, stops queued or running ones if the load was abandoned
            window.forEach(f -> f.cancel(true));
            //cancelled tasks stay in the queue until a worker reaches them, so remove them now
            pool.purge();
        }
    }

    /**
     * Wait for a source query, failing if the pool is stopped (the project was deleted) while the query is still
     * running, so a source that ignores interruption cannot block the load
     *
     * @param future source query
     * @param pool   pool running the query
     *
     * @return query result
     *
     * @throws CancellationException if the query was cancelled or the pool was stopped
     */
    private static SourceResult awaitResult(final Future<SourceResult> future, final ThreadPoolExecutor pool)
            throws InterruptedException, ExecutionException
    {
        while (true) {
            try {
                return future.get(1, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                if (pool.isShutdown()) {
                    throw new CancellationException("Node source load pool was stopped");
                }
            }
        }
    }

    /**
     * Query a single source on a pool thread with the loading thread's context classloader
     *
     * @param nodesSource source
     * @param loader      context classloader of the loading thread
     *
     * @return result with nodes and/or error
     */
    private static SourceResult querySourceWithLoader(final ResourceModelSource nodesSource, final ClassLoader loader) {
        final Thread thread = Thread.currentThread();
        final ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        IN_SOURCE_QUERY.set(true);
        try {
            return querySource(nodesSource);
        } finally {
            IN_SOURCE_QUERY.remove();
            thread.setContextClassLoader(previous);
        }
    }

    /**
     * @param source object to describe
     *
     * @return its toString(), or its class name if that fails, so describing a source in a log message can
     * never replace the original failure
     */
    private static String safeToString(final Object source) {
        try {
            return String.valueOf(source);
        } catch (Throwable e) {
            return source.getClass().getName();
        }
    }

    /**
     * @param nodesSource source
     *
     * @return the source description (project, index and type) in brackets, for log messages
     */
    static String sourceContext(final ResourceModelSource nodesSource) {
        return "[" + safeToString(nodesSource) + "]";
    }

    /**
     * @param nodesSource source
     *
     * @return the underlying source of a loaded source, e.g. the file path, as a log suffix; empty otherwise
     */
    static String sourceDetail(final ResourceModelSource nodesSource) {
        return nodesSource instanceof LoadedSource
               ? " (source: " + safeToString(((LoadedSource) nodesSource).getDelegate()) + ")"
               : "";
    }

    /**
     * Query a single source, capturing any failure in the result
     *
     * @param nodesSource source
     *
     * @return result with nodes and/or error
     */
    private static SourceResult querySource(final ResourceModelSource nodesSource) {
        INodeSet nodes = null;
        ResourceModelSourceException error = null;
        Throwable cacheFallback = null;
        //keep an enclosing query's slot, for a source that loads another project's nodes on this thread
        final AtomicReference<Throwable> enclosingCacheFailure = CACHE_FAILURE.get();
        final AtomicReference<Throwable> cacheFailure = new AtomicReference<>();
        CACHE_FAILURE.set(cacheFailure);
        try {
            logger.debug("Loading nodes from {}", nodesSource);
            long start = System.nanoTime();
            nodes = nodesSource.getNodes();
            if (null == nodes) {
                logger.warn("Empty nodes result from " + sourceContext(nodesSource));
            }
            //a caching source catches the failure, records it with StoreExceptionHandler and returns cached nodes
            cacheFallback = cacheFailure.get();
            if (null != cacheFallback) {
                logger.warn(
                        "Loading nodes from {} failed after {} ms, using {} cached nodes: {}",
                        nodesSource,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                        nodeCount(nodes),
                        cacheFallback.getMessage()
                );
            } else {
                logger.debug(
                        "Loaded {} nodes from {} in {} ms",
                        nodeCount(nodes),
                        nodesSource,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                );
            }
            if (nodesSource instanceof ResourceModelSourceErrors errs) {
                List<String> modelSourceErrors = errs.getModelSourceErrors();
                if (modelSourceErrors != null && !modelSourceErrors.isEmpty()) {
                    logger.error("Some errors getting nodes from " + sourceContext(nodesSource) + ": " + modelSourceErrors);
                    error = new ResourceModelSourceException(
                            //one error per line, so the node sources page shows each error on its own line
                            String.join("\n", modelSourceErrors)
                    );
                }
            }
        } catch (Throwable e) {
            final String message = "Cannot get nodes from " + sourceContext(nodesSource) + ": " + e.getMessage()
                                   + sourceDetail(nodesSource);
            logger.error(message);
            logger.debug(message, e);
            error = e instanceof Exception
                    ? new ResourceModelSourceException(e.getMessage(), (Exception) e)
                    : new ResourceModelSourceException(e.getMessage());
        } finally {
            if (null == enclosingCacheFailure) {
                CACHE_FAILURE.remove();
            } else {
                CACHE_FAILURE.set(enclosingCacheFailure);
            }
        }
        return new SourceResult(nodes, error, cacheFallback);
    }

    /**
     * Node count for log messages. Never fails the load: a node set that cannot report its size is logged as
     * "unknown", and the merge reports the problem.
     *
     * @param nodes nodes, may be null
     *
     * @return node count, or "unknown"
     */
    private static String nodeCount(final INodeSet nodes) {
        if (null == nodes) {
            return "0";
        }
        try {
            return String.valueOf(nodes.getNodes().size());
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    /**
     * @return the set of exceptions produced by the last attempt to invoke all node providers
     */
    @Override
    public ArrayList<Throwable> getResourceModelSourceExceptions() {
        synchronized (nodesSourceExceptions) {
            return new ArrayList<>(nodesSourceExceptions.values());
        }
    }
    /**
     * @return the set of exceptions produced by the last attempt to invoke all node providers
     */
    @Override
    public Map<String,Throwable> getResourceModelSourceExceptionsMap() {
        synchronized (nodesSourceExceptions) {
            return Collections.unmodifiableMap(new HashMap<>(nodesSourceExceptions));
        }
    }

    public List<ReadableProjectNodes> getResourceModelSources() {
        List<LoadedResourceModelSource> resourceModelSources = getResourceModelSourcesInternal();
        return
            resourceModelSources.stream()
                                .map(i -> (ReadableProjectNodes) i)
                                .collect(Collectors.toList());
    }

    /**
     * The sources a load queries and the init failures of that same source list, taken together so a concurrent
     * config reload cannot replace one without the other.
     *
     * @param sources             the sources, as of this snapshot
     * @param initFailures        sources that failed to initialize when this list was opened
     * @param publishInitFailures true if this is the first load since the sources were opened
     */
    private record SourceSnapshot(
            List<LoadedResourceModelSource> sources,
            Map<String, Exception> initFailures,
            boolean publishInitFailures
    ) {
    }

    /**
     * Takes the source list, the init failures of that list and the publish flag together, under the lock that
     * guards config reloads, so a load reports the init failures of the sources it queried and not of a list a
     * concurrent reload replaced. Clears the publish flag: the init failures are published to the shared errors
     * once, by the load that takes this snapshot.
     * @return the snapshot for one load
     */
    private synchronized SourceSnapshot snapshotSources() {
        final List<LoadedResourceModelSource> sources = new ArrayList<>(getResourceModelSourcesInternal());
        synchronized (nodesSourceInitExceptions) {
            final SourceSnapshot snapshot = new SourceSnapshot(
                    sources,
                    new HashMap<>(nodesSourceInitExceptions),
                    initFailuresUnpublished
            );
            initFailuresUnpublished = false;
            return snapshot;
        }
    }

    private synchronized List<LoadedResourceModelSource> getResourceModelSourcesInternal() {
        //determine if sources need to be reloaded
        final long lastMod = projectConfig.getConfigLastModifiedTime()!=null? projectConfig.getConfigLastModifiedTime().getTime():0;
        if (lastMod > nodesSourcesLastReload) {
            unloadSources();
        }
        if (!sourcesOpened) {
            loadResourceModelSources();
            sourcesOpened = true;
        }
        return nodesSourceList;
    }

    @Data @RequiredArgsConstructor
    public static final class ProjectWriteableNodes implements WriteableProjectNodes {
        final WriteableModelSource writeableSource;
        final int index;
        final String type;
    }

    public Collection<WriteableProjectNodes> getWriteableResourceModelSources() {
        //determine if sources need to be reloaded
        List<LoadedResourceModelSource> resourceModelSources = getResourceModelSourcesInternal();
        return
                resourceModelSources.stream()
                                    .filter(i -> i.getSourceType() == SourceType.READ_WRITE)
                                    .map(i -> new ProjectWriteableNodes(i.getWriteable(), i.getIndex(), i.getType()))
                                    .collect(Collectors.toList());
    }

    @Override
    public void close() throws IOException {
        unloadSources();
    }

    /**
     * Clear the sources list and close all plugin loader references
     */
    private synchronized void unloadSources() {
        nodesSourceList = new ArrayList<>();
        synchronized (nodesSourceInitExceptions) {
            nodesSourceInitExceptions.clear();
        }
        Closeables.closeQuietly(nodeSourceReferences);
        nodeSourceReferences = new HashSet<>();
        sourcesOpened = false;
    }

    private void loadResourceModelSources() {
        Map<String,Exception> exceptions = Collections.synchronizedMap(new HashMap<>());
        Set<String> validSources = new HashSet<>();
        //generate Configuration for file source
        if (projectConfig.hasProperty(PROJECT_RESOURCES_FILE_PROPERTY)) {
            logger.error("Project config: " + PROJECT_RESOURCES_FILE_PROPERTY + " is no longer supported.");
        }
        if (projectConfig.hasProperty(PROJECT_RESOURCES_URL_PROPERTY)) {
            logger.error("Project config: " + PROJECT_RESOURCES_URL_PROPERTY + " is no longer supported.");
        }
        String name = projectConfig.getName();

        final List<Map<String, Object>> list = listResourceModelConfigurations();
        int i = 1;
        for (final Map<String, Object> map : list) {
            final String providerType = (String) map.get("type");
            final Properties props = (Properties) map.get("props");
            final Properties extraProps = (Properties) map.get("extraProps");

            logger.info("Source #" + i + " (" + providerType + "): loading with properties: " + props);
            try {
                nodesSourceList.add(
                        loadResourceModelSource(
                                providerType, props,extraProps, shouldCacheForType(providerType),
                                i + ".source",
                                i
                        )
                );
                validSources.add(i + ".source" );
            } catch (ExecutionServiceException e) {
                logger.error(String.format(
                        "Failed loading resource model source #%d in project %s, skipping: %s",
                        i,
                        name,
                        e.getMessage()
                ), e);
                exceptions.put(i + ".source" ,e);
            }
            i++;
        }
        synchronized (nodesSourceInitExceptions) {
            nodesSourceInitExceptions.clear();
            nodesSourceInitExceptions.putAll(exceptions);
            initFailuresUnpublished = true;
        }
        synchronized (nodesSourceExceptions) {
            nodesSourceExceptions.putAll(exceptions);
            for (String validSource : validSources) {
                nodesSourceExceptions.remove(validSource);
            }
        }

        Date configLastModifiedTime = projectConfig.getConfigLastModifiedTime();
        nodesSourcesLastReload = configLastModifiedTime!=null?configLastModifiedTime.getTime():-1;
    }


    private File getResourceModelSourceFileCacheForType(String ident) {
        File file = new File(varDir, "resourceModelSourceCache/" + projectConfig.getName() + "/" + ident + ".xml");
        if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
            logger.warn("Failed to create cache dirs for source file cache");
        }
        return file;
    }

    class StoreExceptionHandler implements ExceptionCatchingResourceModelSource.ExceptionHandler {
        String sourceIdent;

        StoreExceptionHandler(final String sourceIdent) {
            this.sourceIdent = sourceIdent;
        }

        @Override
        public void handleException(final Throwable t, final ResourceModelSource origin) {
            nodesSourceExceptions.put(sourceIdent, t);
            final AtomicReference<Throwable> cacheFailure = CACHE_FAILURE.get();
            if (null != cacheFailure) {
                cacheFailure.set(t);
            }
        }
    }

    /**
     * @param nodes IProjectNodes
     *
     * @return model source view of the nodes
     */
    public static ResourceModelSource asModelSource(IProjectNodes nodes) {
        return new ProjectNodesSource(nodes);
    }

    /**
     * implements ResourceModelSource by wrapping IProjectNodes
     */
    private static class ProjectNodesSource implements ResourceModelSource {
        IProjectNodes nodes;

        ProjectNodesSource(final IProjectNodes nodes) {
            this.nodes = nodes;
        }

        @Override
        public INodeSet getNodes() {
            return nodes.getNodeSet();
        }
    }

    /**
     * @param origin origin source
     * @param ident  unique identity for this cached source, used in filename
     * @param descr  description of the source, used in logging
     *
     * @return new source
     */
    private ResourceModelSource createCachingSource(
            ResourceModelSource origin,
            String ident,
            String descr
    )
    {
        return createCachingSource(origin, ident, descr, SourceFactory.CacheType.BOTH, true);
    }

    /**
     * @param logging
     * @param origin origin source
     * @param ident  unique identity for this cached source, used in filename
     * @param descr  description of the source, used in logging
     * @param logging if true, log cache access
     *
     * @return new source
     */
    public ResourceModelSource createCachingSource(
            ResourceModelSource origin,
            String ident,
            String descr,
            SourceFactory.CacheType type,
            final boolean logging
    )
    {
        final File file = getResourceModelSourceFileCacheForType(ident);
        final ResourceModelSourceService nodesSourceService = resourceModelSourceService;
        final ResourceFormatGeneratorService resourceFormatGeneratorService = getResourceFormatGeneratorService();
        final Properties fileSourceConfig = generateFileSourceConfigurationProperties(
                file.getAbsolutePath(),
                ResourceXMLFormatGenerator.SERVICE_PROVIDER_TYPE, false, false
        );
        try {
            ResourceModelSource fileSource = nodesSourceService.getSourceForConfiguration("file", fileSourceConfig);

            ResourceFormatGenerator generatorForFormat = resourceFormatGeneratorService.getGeneratorForFormat
                    (ResourceXMLFormatGenerator.SERVICE_PROVIDER_TYPE);

            String ident1 = "[ResourceModelSource: " + descr + ", project: " + projectConfig.getName() + "]";
            StoreExceptionHandler handler = new StoreExceptionHandler(ident);
            ResourceModelSourceCache cache = new FileResourceModelSourceCache(
                    file,
                    generatorForFormat,
                    fileSource
            );
            if(logging) {
                cache = new LoggingResourceModelSourceCache(cache, ident1);
            }
            return SourceFactory.cachedSource(
                    origin,
                    ident1,
                    handler,
                    cache,
                    type
            );
        } catch (UnsupportedFormatException | ExecutionServiceException e) {
            e.printStackTrace();
        }
        return null;
    }

    private ResourceFormatGeneratorService getResourceFormatGeneratorService() {
        return resourceFormatGeneratorService;
    }


    interface LoadedResourceModelSource extends ResourceModelSource, ReadableProjectNodes {
        int getIndex();

        String getType();
    }

    static class LoadedSource
            extends DelegateResourceModelSource implements LoadedResourceModelSource
    {
        @Getter final String project;
        @Getter final int index;
        @Getter final String type;

        /**
         * @param project  project name
         * @param index    configured source index, from resources.source.N
         * @param type     source provider type
         * @param delegate source to delegate to
         */
        LoadedSource(
                final String project,
                final int index,
                final String type,
                final ResourceModelSource delegate
        )
        {
            super(delegate);
            this.project = project;
            this.index = index;
            this.type = type;
        }

        /**
         * @return label identifying the source by project, index and type, e.g. "project=Foo source #3 (aws-ec2)"
         */
        @Override
        public String toString() {
            return "project=" + project + " source #" + index + " (" + type + ")";
        }

        @Override
        public ResourceModelSource getSource() {
            return getDelegate();
        }
    }

    private LoadedResourceModelSource loadResourceModelSource(
            String type,
            Properties configuration,
            Properties extraConfiguration,
            boolean useCache,
            String ident,
            int index
    ) throws ExecutionServiceException
    {

        configuration.put("project", projectConfig.getName());

        CloseableProvider<ResourceModelSource> sourceForConfiguration ;

        if (null == nodeSourceLoader) {
            sourceForConfiguration = resourceModelSourceService.getCloseableSourceForConfiguration(type, configuration);
        } else {
            try {
                NodeSourceLoaderConfig nodeSourceLoaderConfig = nodeSourceLoader.getSourceForConfiguration(projectConfig.getName(),
                                                                             new SourceDefinitionImpl(type,configuration,extraConfiguration,ident,index)
                );
                sourceForConfiguration = nodeSourceLoaderConfig.getCloseableProvider();
            } catch (Throwable e) {
                throw new ExecutionServiceException(e, "Could not create node source: " + e.getMessage());
            }
            if (sourceForConfiguration == null) {
                throw new ExecutionServiceException("Could not create node source: not found");
            }
        }

        nodeSourceReferences.add(sourceForConfiguration);
        if (useCache) {
            return new LoadedSource(
                    projectConfig.getName(),
                    index,
                    type,
                    createCachingSource(sourceForConfiguration.getProvider(), ident, ident + " (" + type + ")")
            );
        } else {

            return new LoadedSource(
                    projectConfig.getName(),
                    index,
                    type, sourceForConfiguration.getProvider()
            );
        }
    }

    private Properties generateFileSourceConfigurationProperties(
            String filepath, String format, boolean generate,
            boolean includeServerNode
    )
    {
        final FileResourceModelSource.Configuration build = FileResourceModelSource.Configuration.build();
        build.file(filepath);
        if (null != format) {
            build.format(format);
        }
        build.project(projectConfig.getName());
        build.generateFileAutomatically(generate);
        build.includeServerNode(includeServerNode);

        return build.getProperties();
    }


    /**
     * list the configurations of resource model providers.
     * @return a list of maps containing:
     * <ul>
     * <li>type - provider type name</li>
     * <li>props - configuration properties</li>
     * </ul>
     */
    @Override
    public synchronized List<Map<String, Object>> listResourceModelConfigurations(){
        Map propertiesMap = projectConfig.getProperties();
        Properties properties = new Properties();
        properties.putAll(propertiesMap);
        return listResourceModelConfigurations(properties);
    }

    /**
     * list the configurations of resource model providers.
     *
     * @return a list of PluginConfiguration
     */
    @Override
    public synchronized List<ExtPluginConfiguration> listResourceModelPluginConfigurations() {
        return listPluginConfigurations(
                projectConfig.getProjectProperties(),
                RESOURCES_SOURCE_PROP_PREFIX,
                ServiceNameConstants.ResourceModelSource
        );
    }

    /**
     * list the configurations of node enhancer providers.
     *
     * @return a list of PluginConfiguration
     */
    @Override
    public synchronized List<ExtPluginConfiguration> listNodeEnhancerConfigurations() {
        return listPluginConfigurations(
                projectConfig.getProjectProperties(),
                NODE_ENHANCER_PROP_PREFIX,
                ServiceNameConstants.NodeEnhancer
        );
    }


    /**
     * @return Properties form for the serialized list of model source configurations
     */
    public static Properties serializeResourceModelConfigurations(final List<Map<String, Object>> configs) {
        Properties projProps = new Properties();
        int count = 1;
        for (Map<String, Object> config : configs) {

            String prefix = FrameworkProject.RESOURCES_SOURCE_PROP_PREFIX + "." + count + ".";
            String type = config.get("type").toString();
            Properties props = (Properties) config.get("props");
            projProps.setProperty(prefix + "type", type);
            for (String k : props.stringPropertyNames()) {
                String v = props.getProperty(k);
                projProps.setProperty(prefix + "config." + k, v);
            }
            count++;
        }
        return projProps;
    }

    /**
     * @return Properties form for the serialized list of indexed plugin configurations with a prefix
     */
    public static Properties serializePluginConfigurations(String prefix, final List<PluginConfiguration> configs) {
        Properties projProps = new Properties();
        int count = 1;
        for (PluginConfiguration config : configs) {

            serializeProp(prefix, projProps, count, config);
            count++;
        }
        return projProps;
    }

    public static void serializeProp(
            final String prefix,
            final Properties projProps,
            final int count,
            final PluginConfiguration config
    )
    {
        String propPrefix = prefix + "." + count + ".";
        projProps.setProperty(propPrefix + "type", config.getProvider());
        Map<String, Object> configuration = config.getConfiguration();
        for (String k : configuration.keySet()) {
            Object v = configuration.get(k);
            projProps.setProperty(propPrefix + "config." + k, v.toString());
        }
    }

    /**
     * @param extra if true, include extra data
     * @return Properties form for the serialized list of indexed plugin configurations with a prefix
     */
    public static Properties serializePluginConfigurations(
            String prefix,
            final List<ExtPluginConfiguration> configs,
            boolean extra
    )
    {
        Properties projProps = new Properties();
        int count = 1;
        for (ExtPluginConfiguration config : configs) {
            String propPrefix = prefix + "." + count + ".";
            serializeProp(prefix, projProps, count, config);
            if (extra && config.getExtra() != null && config.getExtra().size() > 0) {
                Properties extraProperties = generateExtraProperties(propPrefix, config.getExtra());
                extraProperties.forEach((key, value) -> {
                    if(!projProps.containsKey(key)){
                        projProps.put(key, value);
                    }
                });
            }
            count++;
        }
        return projProps;
    }

    public static Properties generateExtraProperties(String propPrefix , Map<String, Object> extra){
        Properties extraProps = new Properties();

        for (String s : extra.keySet()) {
            if(extra.get(s) instanceof Map){
                Properties subprops = generateExtraProperties(propPrefix + s +".", (Map)extra.get(s));
                extraProps.putAll(subprops);
            }else{
                extraProps.setProperty(propPrefix + s, extra.get(s).toString());
            }
        }
        return extraProps;
    }

    /**
     * Return a list of resource model configuration
     * @param props properties
     * @return List of Maps, each map containing "type": String, "props":Properties
     */
    public static List<Map<String, Object>> listResourceModelConfigurations(final Properties props) {
        final ArrayList<Map<String, Object>> list = new ArrayList<>();
        int i = 1;
        boolean done = false;
        while (!done) {
            final String prefix = RESOURCES_SOURCE_PROP_PREFIX + "." + i;
            if (props.containsKey(prefix + ".type")) {
                final String providerType = props.getProperty(prefix + ".type");
                final Properties configProps = new Properties();
                final Properties extraConfigProps = new Properties();
                final int len = (prefix + ".config.").length();
                for (final Object o : props.keySet()) {
                    final String key = (String) o;
                    if (key.startsWith(prefix + ".config.")) {
                        configProps.setProperty(key.substring(len), props.getProperty(key));
                    }
                }
                final int extraLen = (prefix+".").length();
                for (final Object o : props.keySet()) {
                    final String key = (String) o;
                    if (key.startsWith(prefix) && !key.startsWith(prefix + ".config.") && !key.startsWith(prefix + ".type")) {
                        extraConfigProps.setProperty(key.substring(extraLen), props.getProperty(key));
                    }
                }
                final HashMap<String, Object> map = new HashMap<>();
                map.put("type", providerType);
                map.put("props", configProps);
                map.put("extraProps", extraConfigProps);
                list.add(map);
            } else {
                done = true;
            }
            i++;
        }
        return list;
    }

    /**
     * Return a list of resource model configuration
     *
     * @param serviceName
     * @param keyprefix prefix for properties
     * @return List of Maps, each map containing "type": String, "props":Properties
     */
    public List<ExtPluginConfiguration> listPluginConfigurations(final String keyprefix, final String serviceName)
    {
        return listPluginConfigurations(keyprefix, serviceName, true);
    }

    /**
     * Return a list of resource model configuration
     *
     * @param serviceName
     * @param keyprefix   prefix for properties
     * @return List of Maps, each map containing "type": String, "props":Properties
     */
    public List<ExtPluginConfiguration> listPluginConfigurations(
            final String keyprefix,
            final String serviceName,
            boolean extra
    )
    {
        return listPluginConfigurations(projectConfig.getProjectProperties(), keyprefix, serviceName, extra);
    }

    /**
     * Return a list of resource model configuration
     *
     * @param serviceName service name
     * @param props       properties
     * @param keyprefix   prefix for properties
     * @return List of Maps, each map containing "type": String, "props":Properties
     */
    public static List<ExtPluginConfiguration> listPluginConfigurations(
            final Map<String, String> props,
            final String keyprefix,
            final String serviceName
    )
    {
        return listPluginConfigurations(props, keyprefix, serviceName, false);

    }

    /**
     * Return a list of resource model configuration
     *
     * @param serviceName service name
     * @param props       properties
     * @param keyprefix   prefix for properties
     * @return List of Maps, each map containing "type": String, "props":Properties
     */
    public static List<ExtPluginConfiguration> listPluginConfigurations(
            final Map<String, String> props,
            final String keyprefix,
            final String serviceName,
            final boolean extra
    )
    {
        final ArrayList<ExtPluginConfiguration> list = new ArrayList<>();
        int i = 1;
        boolean done = false;
        while (!done) {
            final String prefix = keyprefix + "." + i;
            if (props.containsKey(prefix + ".type")) {
                final String providerType = props.get(prefix + ".type");
                final Map<String, Object> configProps = new HashMap<>();
                final Map<String, Object> extraData = extra ? new HashMap<>() : null;
                final int len = (prefix + ".config.").length();
                for (final Object o : props.keySet()) {
                    final String key = (String) o;
                    if (key.startsWith(prefix + ".config.")) {
                        configProps.put(key.substring(len), props.get(key));
                    }
                }
                if (extra) {
                    Map<String, Object> extraConfig = new HashMap<>();
                    //list all extra props
                    for (String s : props.keySet()) {
                        if (s.startsWith(prefix + ".")) {
                            String suffix = s.substring(prefix.length() + 1);
                            if (!"type".equalsIgnoreCase(suffix) && !suffix.startsWith("config.")) {
                                extraConfig.put(suffix, props.get(s));
                            }
                        }
                    }

                    Map<String, Object> extraMap = createMapExtraProperties(extraConfig );
                    if(extraMap.size()>0){
                        extraData.putAll(extraMap);
                    }
                }
                list.add(new SimplePluginConfiguration(serviceName, providerType, configProps, extraData));
            } else {
                done = true;
            }
            i++;
        }
        return list;
    }

    public static Map<String, Object> createMapExtraProperties(final Map<String, Object> extraProps){
        Map<String, Object> extraMap = new HashMap<>();

        for (String key : extraProps.keySet()) {
            String[] paths = key.split("\\.");
            Map<String, Object> nestedMap = new HashMap<>();

            for (int i = 0; i < paths.length; i++) {
                String path = paths[i];
                if (i < paths.length-1) {
                    Map<String, Object> newMap = new HashMap<>();
                    if(i==0){
                        extraMap.putIfAbsent(path, newMap);
                        nestedMap = (Map)extraMap.get(path);
                    }else{
                        nestedMap.putIfAbsent(path, newMap);
                        nestedMap = (Map)nestedMap.get(path);
                    }

                } else {
                    if(i==0){
                        extraMap.putIfAbsent(path, extraProps.get(key));
                    }else{
                        nestedMap.put(path, extraProps.get(key));
                    }

                }
            }
        }
        return extraMap;
    }


    public IRundeckProjectConfig getProjectConfig() {
        return projectConfig;
    }
}
