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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.IJobChangeListener;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexService.Answer;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexService.Source;
import ru.taximaxim.codekeeper.ui.localizations.Messages;

class GitAuthorIndexServiceTest {

    private static final BooleanSupplier NEVER = () -> false;

    @TempDir
    Path temporary;

    private final List<String> telemetry = new CopyOnWriteArrayList<>();

    @Test
    void firstRequestBuildsFullIndexAndStoresIt() throws Exception {
        try (var git = twoCommits()) {
            var runner = new ThreadRunner(NEVER);
            var store = store();
            var service = new GitAuthorIndexService(store, runner,
                    telemetry::add);

            Answer answer = service.authors(gitDirectory(git), "", git.head(),
                    Set.of("a.sql", "b.sql"), NEVER);
            runner.joinAll();

            assertEquals(Source.FULL, answer.source());
            assertEquals(Map.of("a.sql", "Alice", "b.sql", "Bob"),
                    answer.authors());
            assertFalse(answer.cancelled());
            assertNotNull(store.exact(gitDirectory(git), "", git.head().name()));
            assertEquals(1, telemetry.size());
            assertTrue(telemetry.get(0).startsWith(
                    "pgCodeKeeper Git author index: source=full "),
                    telemetry.get(0));
            assertTrue(telemetry.get(0).contains(" stored=true "),
                    telemetry.get(0));
        }
    }

    @Test
    void secondRequestIsHitWithoutWalk() throws Exception {
        try (var git = twoCommits()) {
            var runner = new ThreadRunner(NEVER);
            var service = new GitAuthorIndexService(store(), runner,
                    telemetry::add);
            service.authors(gitDirectory(git), "", git.head(),
                    Set.of("a.sql"), NEVER);
            runner.joinAll();

            Answer second = service.authors(gitDirectory(git), "", git.head(),
                    Set.of("a.sql", "b.sql"), NEVER);

            assertEquals(Source.HIT, second.source());
            assertTrue(second.fromMemory());
            assertEquals(Map.of("a.sql", "Alice", "b.sql", "Bob"),
                    second.authors());
            assertEquals(1, runner.runs.get());
        }
    }

    @Test
    void requestIsAnsweredBeforeBackgroundBuildCompletes() throws Exception {
        try (var git = twoCommits()) {
            var gate = new CountDownLatch(1);
            AtomicInteger checks = new AtomicInteger();
            var runner = new ThreadRunner(() -> {
                if (checks.incrementAndGet() > 1) {
                    await(gate);
                }
                return false;
            });
            var store = store();
            var service = new GitAuthorIndexService(store, runner,
                    telemetry::add);

            Answer answer = service.authors(gitDirectory(git), "", git.head(),
                    Set.of("b.sql"), NEVER);

            assertEquals(Map.of("b.sql", "Bob"), answer.authors());
            assertNull(store.exact(gitDirectory(git), "", git.head().name()));
            gate.countDown();
            runner.joinAll();
            assertNotNull(store.exact(gitDirectory(git), "", git.head().name()));
        }
    }

    @Test
    void concurrentRequestJoinsRunningBuild() throws Exception {
        try (var git = twoCommits()) {
            var gate = new CountDownLatch(1);
            var runner = new ThreadRunner(() -> {
                await(gate);
                return false;
            });
            var service = new GitAuthorIndexService(store(), runner,
                    telemetry::add);
            ObjectId head = git.head();
            Path gitDirectory = gitDirectory(git);

            var first = new RequestThread(() -> service.authors(gitDirectory,
                    "", head, Set.of("a.sql", "b.sql"), NEVER));
            runner.awaitRuns(1);
            var second = new RequestThread(() -> service.authors(gitDirectory,
                    "", head, Set.of("a.sql", "b.sql"), NEVER));
            second.awaitWaiting();
            gate.countDown();

            assertEquals(Source.FULL, first.answer().source());
            assertEquals(Source.HIT, second.answer().source());
            assertEquals(Map.of("a.sql", "Alice", "b.sql", "Bob"),
                    first.answer().authors());
            assertEquals(Map.of("a.sql", "Alice", "b.sql", "Bob"),
                    second.answer().authors());
            assertEquals(1, runner.runs.get());
            runner.joinAll();
        }
    }

    @Test
    void requestForAnotherHeadWaitsThenTransfers() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId first = git.commit("Alice", 100, Map.of("a.sql", "a"),
                    Set.of());
            ObjectId second = git.commit("Bob", 200, Map.of("b.sql", "b"),
                    Set.of());
            var gate = new CountDownLatch(1);
            var runner = new ThreadRunner(() -> {
                await(gate);
                return false;
            });
            var service = new GitAuthorIndexService(store(), runner,
                    telemetry::add);
            Path gitDirectory = gitDirectory(git);

            var old = new RequestThread(() -> service.authors(gitDirectory,
                    "", first, Set.of("a.sql"), NEVER));
            runner.awaitRuns(1);
            var current = new RequestThread(() -> service.authors(gitDirectory,
                    "", second, Set.of("a.sql", "b.sql"), NEVER));
            current.awaitWaiting();
            gate.countDown();

            assertEquals(Source.FULL, old.answer().source());
            Answer answer = current.answer();
            assertEquals(Source.RANGE, answer.source());
            assertEquals(1, answer.commitsAdded());
            assertEquals(Map.of("a.sql", "Alice", "b.sql", "Bob"),
                    answer.authors());
            assertEquals(2, runner.runs.get());
            runner.joinAll();
        }
    }

    @Test
    void cancelledRequestLeavesBuildToFinishAndStore() throws Exception {
        try (var git = twoCommits()) {
            var gate = new CountDownLatch(1);
            var runner = new ThreadRunner(() -> {
                await(gate);
                return false;
            });
            var store = store();
            var service = new GitAuthorIndexService(store, runner,
                    telemetry::add);
            AtomicBoolean requestCancelled = new AtomicBoolean();
            Path gitDirectory = gitDirectory(git);
            ObjectId head = git.head();

            var request = new RequestThread(() -> service.authors(gitDirectory,
                    "", head, Set.of("a.sql"), requestCancelled::get));
            runner.awaitRuns(1);
            requestCancelled.set(true);

            Answer answer = request.answer();
            assertTrue(answer.cancelled());
            assertTrue(answer.authors().isEmpty());
            gate.countDown();
            runner.joinAll();
            assertNotNull(store.exact(gitDirectory, "", head.name()));
        }
    }

    @Test
    void cancelledBuildStoresNothingAndNextRequestRebuilds() throws Exception {
        try (var git = twoCommits()) {
            var runner = new ThreadRunner(() -> true);
            var store = store();
            var service = new GitAuthorIndexService(store, runner,
                    telemetry::add);

            Answer cancelled = service.authors(gitDirectory(git), "",
                    git.head(), Set.of("a.sql"), NEVER);
            runner.joinAll();

            assertTrue(cancelled.cancelled());
            assertNull(store.exact(gitDirectory(git), "", git.head().name()));
            runner.cancelled = NEVER;
            Answer rebuilt = service.authors(gitDirectory(git), "", git.head(),
                    Set.of("a.sql"), NEVER);
            assertEquals(Source.FULL, rebuilt.source());
            assertEquals(Map.of("a.sql", "Alice"), rebuilt.authors());
            assertEquals(2, runner.runs.get());
            runner.joinAll();
        }
    }

    @Test
    void unbornHeadAnswersNothing() throws Exception {
        Path repository = temporary.resolve("unborn");
        try (Git git = Git.init().setDirectory(repository.toFile()).call()) {
            Path gitDirectory = git.getRepository().getDirectory().toPath();
            assertNull(git.getRepository().resolve(Constants.HEAD));
            var runner = new ThreadRunner(NEVER);
            var store = store();
            var service = new GitAuthorIndexService(store, runner,
                    telemetry::add);

            Answer answer = service.authors(gitDirectory, "", null,
                    Set.of("a.sql"), NEVER);

            assertEquals(Source.NONE, answer.source());
            assertTrue(answer.authors().isEmpty());
            assertEquals(0, runner.runs.get());
            assertFalse(Files.exists(store.cacheFile(gitDirectory, "")));
        }
    }

    @Test
    void mergeOnlyPathIsAnsweredFromTheIndex() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("base.sql", "base"), Set.of());
            git.branch("side", "master");
            git.checkout("side");
            git.commit("Dan", 200, Map.of("side.sql", "side"), Set.of());
            git.checkout("master");
            git.mergeAdding("Eve", 300, "side",
                    Map.of("merge-only.sql", "merge"));
            var runner = new ThreadRunner(NEVER);
            var service = new GitAuthorIndexService(store(), runner,
                    telemetry::add);
            service.authors(gitDirectory(git), "", git.head(),
                    Set.of("base.sql"), NEVER);
            runner.joinAll();

            Answer answer = service.authors(gitDirectory(git), "", git.head(),
                    Set.of("merge-only.sql"), NEVER);

            assertEquals(Source.HIT, answer.source());
            assertTrue(answer.authors().isEmpty());
            assertEquals(1, runner.runs.get());
        }
    }

    @Test
    void jobRunnerSchedulesSystemJobWithDecoratePriority() throws Exception {
        String name = Messages.DiffTableViewer_reading_git_history;
        AtomicReference<Job> scheduled = new AtomicReference<>();
        IJobChangeListener listener = new JobChangeAdapter() {

            @Override
            public void scheduled(IJobChangeEvent event) {
                if (name.equals(event.getJob().getName())) {
                    scheduled.compareAndSet(null, event.getJob());
                }
            }
        };
        var started = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        AtomicReference<BooleanSupplier> signal = new AtomicReference<>();
        Job.getJobManager().addJobChangeListener(listener);
        try {
            GitAuthorIndexService.jobRunner().run(name, cancelled -> {
                signal.set(cancelled);
                started.countDown();
                long deadline = System.nanoTime()
                        + TimeUnit.SECONDS.toNanos(10);
                while (!cancelled.getAsBoolean()
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                finished.countDown();
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));

            Job job = scheduled.get();
            assertNotNull(job);
            assertTrue(job.isSystem());
            assertEquals(Job.DECORATE, job.getPriority());
            assertFalse(signal.get().getAsBoolean());
            job.cancel();
            assertTrue(finished.await(10, TimeUnit.SECONDS));
            assertTrue(signal.get().getAsBoolean());
        } finally {
            Job.getJobManager().removeJobChangeListener(listener);
        }
    }

    private GitHistoryFixture twoCommits() throws Exception {
        var git = GitHistoryFixture.init(temporary.resolve("repo"));
        git.commit("Alice", 100, Map.of("a.sql", "a"), Set.of());
        git.commit("Bob", 200, Map.of("b.sql", "b"), Set.of());
        return git;
    }

    private GitAuthorIndexStore store() {
        return new GitAuthorIndexStore(temporary.resolve("cache"));
    }

    private static Path gitDirectory(GitHistoryFixture git) {
        return git.repository().getDirectory().toPath();
    }

    private static void await(CountDownLatch gate) {
        try {
            assertTrue(gate.await(10, TimeUnit.SECONDS), "gate never opened");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Runs every background build on its own thread with the cancellation
     * signal current at the time the build starts.
     */
    private static final class ThreadRunner
            implements GitAuthorIndexService.BackgroundRunner {

        private final AtomicInteger runs = new AtomicInteger();
        private final List<Thread> threads = new CopyOnWriteArrayList<>();
        private volatile BooleanSupplier cancelled;

        private ThreadRunner(BooleanSupplier cancelled) {
            this.cancelled = cancelled;
        }

        @Override
        public void run(String name, Consumer<BooleanSupplier> task) {
            BooleanSupplier signal = cancelled;
            Thread thread = new Thread(() -> task.accept(signal), name);
            threads.add(thread);
            runs.incrementAndGet();
            thread.start();
        }

        void awaitRuns(int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (runs.get() < count) {
                assertTrue(System.nanoTime() < deadline, "build never started");
                Thread.sleep(5);
            }
        }

        void joinAll() throws InterruptedException {
            for (Thread thread : new ArrayList<>(threads)) {
                thread.join(TimeUnit.SECONDS.toMillis(10));
                assertFalse(thread.isAlive(), "build did not finish");
            }
        }
    }

    @FunctionalInterface
    private interface Request {
        Answer call() throws Exception;
    }

    /**
     * Calls the service on its own thread, as a reader job does.
     */
    private static final class RequestThread {

        private final Thread thread;
        private final AtomicReference<Answer> answer = new AtomicReference<>();
        private final AtomicReference<Exception> failure =
                new AtomicReference<>();

        private RequestThread(Request request) {
            thread = new Thread(() -> {
                try {
                    answer.set(request.call());
                } catch (Exception ex) {
                    failure.set(ex);
                }
            });
            thread.start();
        }

        /**
         * Waits until the request parks on a running build.
         */
        void awaitWaiting() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (thread.getState() != Thread.State.TIMED_WAITING) {
                assertTrue(System.nanoTime() < deadline,
                        "request never waited: " + thread.getState());
                Thread.sleep(5);
            }
        }

        Answer answer() throws Exception {
            thread.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(thread.isAlive(), "request did not return");
            if (failure.get() != null) {
                throw failure.get();
            }
            return answer.get();
        }
    }
}
