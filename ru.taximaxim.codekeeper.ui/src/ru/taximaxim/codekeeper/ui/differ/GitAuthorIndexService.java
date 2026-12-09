/*******************************************************************************
 * Copyright 2017-2026 TAXTELECOM, LLC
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
 *******************************************************************************/
package ru.taximaxim.codekeeper.ui.differ;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import ru.taximaxim.codekeeper.ui.Log;
import ru.taximaxim.codekeeper.ui.PerformanceTelemetry;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndex.Attribution;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.Result;
import ru.taximaxim.codekeeper.ui.localizations.Messages;

/**
 * Answers the committed Git authors of project paths from the author index
 * and keeps the index up to date.
 *
 * <p>Answers. A stored snapshot of the HEAD answers at once. Otherwise a
 * background build starts and the request that started it gets the authors
 * of its paths as soon as the build decides them. The build then completes
 * the index and stores it.
 *
 * <p>One build per key. A key is the real path of the {@code .git} directory
 * and the project prefix. A request that finds a build running for its key
 * waits for it and then starts over: the stored snapshot either answers it or
 * becomes the base of a transfer.
 *
 * <p>Cancellation. A cancelled request returns without authors and leaves the
 * build running. A cancelled or failed build stores nothing.
 */
final class GitAuthorIndexService {

    private static final long WAIT_SLICE_MILLIS = 100;
    private static final Object WORKSPACE_LOCK = new Object();
    private static volatile GitAuthorIndexService workspace;

    /**
     * Starts a background build and hands it the cancellation signal of the
     * build.
     */
    @FunctionalInterface
    interface BackgroundRunner {
        void run(String name, Consumer<BooleanSupplier> task);
    }

    enum Source {
        /** A stored snapshot of the HEAD. */
        HIT,
        /** A build that carried over a snapshot of another HEAD. */
        RANGE,
        /** A build that walked the whole history. */
        FULL,
        /** No answer: the HEAD is unborn or the build failed. */
        NONE
    }

    /**
     * Authors of the requested paths that have one, with the way they were
     * obtained.
     */
    record Answer(Map<String, String> authors, Source source,
            boolean fromMemory, int commitsAdded, int commitsDropped,
            int taintedPaths, boolean cancelled) {

        private static final Answer NONE =
                new Answer(Map.of(), Source.NONE, false, 0, 0, 0, false);
        private static final Answer CANCELLED =
                new Answer(Map.of(), Source.NONE, false, 0, 0, 0, true);
    }

    private final GitAuthorIndexStore store;
    private final BackgroundRunner runner;
    private final Consumer<String> telemetry;
    private final Map<String, Build> builds = new HashMap<>();

    GitAuthorIndexService(GitAuthorIndexStore store, BackgroundRunner runner,
            Consumer<String> telemetry) {
        this.store = Objects.requireNonNull(store, "store"); //$NON-NLS-1$
        this.runner = Objects.requireNonNull(runner, "runner"); //$NON-NLS-1$
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry"); //$NON-NLS-1$
    }

    /**
     * Returns the service over the store of the UI plug-in, or null when the
     * plug-in is not running. Builds run as system jobs and report to the
     * performance telemetry.
     */
    static GitAuthorIndexService workspace() {
        GitAuthorIndexStore store = GitAuthorIndexStore.workspaceStore();
        if (store == null) {
            return null;
        }
        GitAuthorIndexService current = workspace;
        if (current != null && current.store == store) {
            return current;
        }
        synchronized (WORKSPACE_LOCK) {
            current = workspace;
            if (current == null || current.store != store) {
                current = new GitAuthorIndexService(store, jobRunner(),
                        PerformanceTelemetry::publish);
                workspace = current;
            }
            return current;
        }
    }

    /**
     * Runs a build as a system job of decorate priority, so it shows no
     * progress dialog and yields to interactive work. Cancelling the job in
     * the Progress view or on shutdown cancels the build.
     */
    static BackgroundRunner jobRunner() {
        return (name, task) -> {
            Job job = new Job(name) {

                @Override
                protected IStatus run(IProgressMonitor monitor) {
                    task.accept(monitor::isCanceled);
                    return monitor.isCanceled() ? Status.CANCEL_STATUS
                            : Status.OK_STATUS;
                }
            };
            job.setSystem(true);
            job.setPriority(Job.DECORATE);
            job.schedule();
        };
    }

    /**
     * Returns the authors of the requested paths at the given HEAD. Blocks
     * until they are known or the request is cancelled.
     *
     * @param head the HEAD commit, or null when HEAD is unborn
     */
    Answer authors(Path gitDirectory, String prefix, ObjectId head,
            Set<String> requested, BooleanSupplier isCancelled) {
        Objects.requireNonNull(gitDirectory, "gitDirectory"); //$NON-NLS-1$
        Objects.requireNonNull(prefix, "prefix"); //$NON-NLS-1$
        Objects.requireNonNull(requested, "requested"); //$NON-NLS-1$
        Objects.requireNonNull(isCancelled, "isCancelled"); //$NON-NLS-1$
        if (head == null) {
            return Answer.NONE;
        }
        String key = key(gitDirectory, prefix);
        while (!isCancelled.getAsBoolean()) {
            GitAuthorIndexStore.Hit hit = store.exact(gitDirectory, prefix,
                    head.name());
            if (hit != null) {
                return new Answer(select(hit.index(), requested), Source.HIT,
                        hit.fromMemory(), 0, 0, 0, false);
            }

            Build running;
            Build started = null;
            synchronized (builds) {
                running = builds.get(key);
                if (running == null) {
                    started = new Build();
                    builds.put(key, started);
                }
            }
            if (started == null) {
                if (!await(running.done, isCancelled)) {
                    return Answer.CANCELLED;
                }
                continue;
            }

            start(key, started, gitDirectory, prefix, head, requested);
            return await(started.answer, isCancelled)
                    ? started.answer.join() : Answer.CANCELLED;
        }
        return Answer.CANCELLED;
    }

    private void start(String key, Build build, Path gitDirectory,
            String prefix, ObjectId head, Set<String> requested) {
        Set<String> paths = Set.copyOf(requested);
        try {
            runner.run(Messages.DiffTableViewer_reading_git_history,
                    buildCancelled -> runBuild(key, build, gitDirectory,
                            prefix, head, paths, buildCancelled));
        } catch (RuntimeException ex) {
            Log.log(Log.LOG_ERROR,
                    Messages.DiffTableViewer_error_reading_git_history, ex);
            finish(key, build, Answer.NONE);
        }
    }

    private void runBuild(String key, Build build, Path gitDirectory,
            String prefix, ObjectId head, Set<String> requested,
            BooleanSupplier buildCancelled) {
        long started = System.nanoTime();
        Answer fallback = Answer.NONE;
        try (Repository repository = new FileRepositoryBuilder()
                .setGitDir(gitDirectory.toFile())
                .setMustExist(true)
                .build()) {
            var builder = new GitAuthorIndexBuilder(repository, prefix,
                    store.maxEntries());
            List<GitAuthorIndex> bases = store.snapshots(gitDirectory, prefix);
            Result result = builder.build(head, bases, requested,
                    authors -> build.answer.complete(
                            decided(authors, builder.progress())),
                    buildCancelled);
            boolean cancelled = buildCancelled.getAsBoolean();
            boolean stored = result.index() != null && !cancelled
                    && store.store(gitDirectory, prefix, result.index());
            if (cancelled) {
                fallback = Answer.CANCELLED;
            }
            telemetry.accept(telemetryLine(result, started, stored, cancelled));
        } catch (IOException | RuntimeException ex) {
            Log.log(Log.LOG_ERROR,
                    Messages.DiffTableViewer_error_reading_git_history, ex);
        } finally {
            finish(key, build, fallback);
        }
    }

    /**
     * Releases the key and wakes the requests that wait for the build. The
     * request that started the build gets the fallback answer if the build
     * ended before it decided the requested paths.
     */
    private void finish(String key, Build build, Answer fallback) {
        synchronized (builds) {
            builds.remove(key, build);
        }
        build.answer.complete(fallback);
        build.done.complete(null);
    }

    private static Answer decided(Map<String, String> authors, Result progress) {
        Source source = progress.source() == GitAuthorIndexBuilder.Source.RANGE
                ? Source.RANGE : Source.FULL;
        return new Answer(Map.copyOf(authors), source, false,
                progress.commitsAdded(), progress.commitsDropped(),
                progress.taintedPaths(), false);
    }

    private static Map<String, String> select(GitAuthorIndex index,
            Set<String> requested) {
        Map<String, String> authors = new LinkedHashMap<>();
        for (String path : requested) {
            Attribution attribution = index.get(path);
            if (attribution != null) {
                authors.put(path, attribution.author());
            }
        }
        return Collections.unmodifiableMap(authors);
    }

    private static String telemetryLine(Result result, long startedNanos,
            boolean stored, boolean cancelled) {
        long buildMillis = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - startedNanos);
        int paths = result.index() == null ? 0 : result.index().size();
        return "pgCodeKeeper Git author index: source=" //$NON-NLS-1$
                + (result.source() == GitAuthorIndexBuilder.Source.RANGE
                        ? "range" : "full") //$NON-NLS-1$ //$NON-NLS-2$
                + " commits_added=" + result.commitsAdded() //$NON-NLS-1$
                + " commits_dropped=" + result.commitsDropped() //$NON-NLS-1$
                + " tainted=" + result.taintedPaths() //$NON-NLS-1$
                + " paths=" + paths //$NON-NLS-1$
                + " commits_walked=" + result.commitsWalked() //$NON-NLS-1$
                + " build_ms=" + buildMillis //$NON-NLS-1$
                + " stored=" + stored //$NON-NLS-1$
                + " cancelled=" + cancelled; //$NON-NLS-1$
    }

    /**
     * Waits for the future in short slices so that a cancelled request
     * returns within one slice.
     *
     * @return true when the future completed, false when the request was
     *         cancelled or the thread was interrupted
     */
    private static boolean await(CompletableFuture<?> future,
            BooleanSupplier isCancelled) {
        while (!isCancelled.getAsBoolean()) {
            try {
                future.get(WAIT_SLICE_MILLIS, TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException ex) {
                // Check the cancellation of the request again.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException ex) {
                return true;
            }
        }
        return false;
    }

    private static String key(Path gitDirectory, String prefix) {
        Path repository;
        try {
            repository = gitDirectory.toRealPath();
        } catch (IOException ex) {
            repository = gitDirectory.toAbsolutePath().normalize();
        }
        return repository + "\n" + prefix; //$NON-NLS-1$
    }

    private static final class Build {

        private final CompletableFuture<Answer> answer =
                new CompletableFuture<>();
        private final CompletableFuture<Void> done = new CompletableFuture<>();
    }
}
