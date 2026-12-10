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
package ru.taximaxim.codekeeper.ui.projectindex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import ru.taximaxim.codekeeper.ui.projectindex.ProjectIndexWarmValidator.CurrentFile;
import ru.taximaxim.codekeeper.ui.projectindex.ProjectIndexWarmValidator.DigestReader;

/**
 * Digest reader that reads a planned list of files ahead of its consumer on
 * worker threads.
 *
 * <p>Why. Opening, reading and hashing every project file one after another is
 * a long chain of system calls. On a warm comparison that chain can outlast the
 * database side, so two workers read the files while the consumer keeps its own
 * order. Two workers halve the wall time at nearly the same CPU time, more
 * workers buy little time for noticeably more CPU.</p>
 *
 * <p>What it does. The workers take the planned files in order, each with a
 * {@link ProjectIndexFiles#digestReader} of its own. The consumer asks for
 * digests one at a time: a planned file waits for its worker result, any other
 * file is read inline. The consumer alone decides what a digest means, so a
 * validation that stops early returns the same result as a sequential one and
 * only the files the workers already started are read in vain.</p>
 *
 * <p>How it ends. {@link #close()} marks the reader closed, interrupts the
 * workers and waits for them, so no input file stays open after it returns.
 * A worker checks the mark before every file and every read buffer, which
 * stops it even when code it calls drops the interrupt. The wait is bounded
 * by ten seconds, so a read that blocks in the operating system cannot hold
 * the comparison. A plan shorter than {@link #MIN_PLANNED_FILES} starts no
 * workers and reads everything inline.</p>
 */
public final class ParallelDigestReader implements DigestReader, AutoCloseable {

    /** Number of worker threads that read the plan. */
    public static final int WORKERS = 2;

    /** Smallest plan worth starting workers for. */
    static final int MIN_PLANNED_FILES = 256;

    static final String THREAD_NAME = "pgCodeKeeper input digest"; //$NON-NLS-1$

    private static final long WAIT_SLICE_MILLIS = 50;
    private static final long CLOSE_WAIT_SECONDS = 10;
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();

    private final DigestReader inline;
    private final BooleanSupplier cancelled;
    private final Map<CurrentFile, Integer> planIndex;
    private final List<CompletableFuture<byte[]>> digests;
    private final ExecutorService workers;
    private volatile boolean closed;

    /**
     * Starts reading the plan.
     *
     * @param planned   files in the order the consumer is expected to ask for
     *                  them
     * @param resolver  resolves a file to its absolute path
     * @param cancelled cancellation probe of this run, consulted by the workers
     *                  and by a consumer waiting for a digest
     */
    public ParallelDigestReader(List<CurrentFile> planned,
            ProjectIndexPathResolver resolver, BooleanSupplier cancelled) {
        Objects.requireNonNull(planned, "planned"); //$NON-NLS-1$
        Objects.requireNonNull(resolver, "resolver"); //$NON-NLS-1$
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled"); //$NON-NLS-1$
        this.inline = ProjectIndexFiles.digestReader(resolver, cancelled);
        if (planned.size() < MIN_PLANNED_FILES) {
            planIndex = Map.of();
            digests = List.of();
            workers = null;
            return;
        }
        List<CurrentFile> plan = List.copyOf(planned);
        planIndex = new HashMap<>(plan.size() * 2);
        digests = new ArrayList<>(plan.size());
        for (int i = 0; i < plan.size(); i++) {
            planIndex.putIfAbsent(plan.get(i), i);
            digests.add(new CompletableFuture<>());
        }
        var next = new AtomicInteger();
        workers = Executors.newFixedThreadPool(WORKERS,
                ParallelDigestReader::newWorker);
        for (int i = 0; i < WORKERS; i++) {
            workers.execute(() -> readPlan(plan, next, resolver));
        }
        workers.shutdown();
    }

    @Override
    public byte[] sha256(CurrentFile file) throws IOException, InterruptedException {
        Integer index = planIndex.get(Objects.requireNonNull(file, "file")); //$NON-NLS-1$
        if (index == null) {
            return inline.sha256(file);
        }
        CompletableFuture<byte[]> digest = digests.get(index);
        while (true) {
            if (cancelled.getAsBoolean()) {
                throw new InterruptedException("Project input digest cancelled"); //$NON-NLS-1$
            }
            try {
                return digest.get(WAIT_SLICE_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                if (workers.isTerminated() && !digest.isDone()) {
                    // A worker stopped before this file, read it here.
                    return inline.sha256(file);
                }
            } catch (ExecutionException ex) {
                throw rethrow(ex.getCause());
            }
        }
    }

    /**
     * Marks the reader closed, interrupts the workers and waits up to ten
     * seconds until they have stopped, even when the calling thread is
     * interrupted meanwhile. Such an interrupt is restored before returning.
     */
    @Override
    public void close() {
        if (workers == null) {
            return;
        }
        closed = true;
        workers.shutdownNow();
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLOSE_WAIT_SECONDS);
        while (!workers.isTerminated()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                break;
            }
            try {
                workers.awaitTermination(left, TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void readPlan(List<CurrentFile> plan, AtomicInteger next,
            ProjectIndexPathResolver resolver) {
        DigestReader reader = ProjectIndexFiles.digestReader(resolver,
                () -> closed || Thread.currentThread().isInterrupted()
                        || cancelled.getAsBoolean());
        int index;
        while ((index = next.getAndIncrement()) < plan.size()) {
            CompletableFuture<byte[]> digest = digests.get(index);
            try {
                digest.complete(reader.sha256(plan.get(index)));
            } catch (InterruptedException ex) {
                digest.completeExceptionally(ex);
                return;
            } catch (IOException | RuntimeException | Error ex) {
                digest.completeExceptionally(ex);
            }
        }
    }

    private static Thread newWorker(Runnable task) {
        Thread thread = new Thread(task,
                THREAD_NAME + ' ' + THREAD_SEQUENCE.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    }

    private static RuntimeException rethrow(Throwable cause)
            throws IOException, InterruptedException {
        if (cause instanceof IOException io) {
            throw io;
        }
        if (cause instanceof InterruptedException interrupted) {
            throw interrupted;
        }
        if (cause instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
    }
}
