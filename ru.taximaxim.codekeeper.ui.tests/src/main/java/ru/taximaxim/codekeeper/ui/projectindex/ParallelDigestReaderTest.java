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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParallelDigestReaderTest {

    @Test
    void servesAFileOutsideThePlanInline(@TempDir Path temp) throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        Map<String, String> readers = new ConcurrentHashMap<>();
        var planned = files.current().subList(0, 300);

        byte[] digest;
        try (var reader = new ParallelDigestReader(planned,
                recording(files, readers), () -> false)) {
            digest = reader.sha256(files.current().get(500));
        }

        Assertions.assertArrayEquals(ManyInputFiles.sha256(files.content(500)),
                digest);
        Assertions.assertEquals(Thread.currentThread().getName(),
                readers.get("500.sql"), readers::toString);
    }

    @Test
    void closeStopsWorkersBeforeThePlanIsRead(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        var resolved = new AtomicInteger();
        var never = new CountDownLatch(1);
        ProjectIndexPathResolver blocking = path -> {
            resolved.incrementAndGet();
            if (!"0.sql".equals(path.relativePath())) {
                try {
                    never.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            return files.resolver().resolve(path);
        };

        byte[] digest;
        try (var reader = new ParallelDigestReader(files.current(), blocking,
                () -> false)) {
            digest = reader.sha256(files.current().getFirst());
        }

        Assertions.assertArrayEquals(ManyInputFiles.sha256(files.content(0)),
                digest);
        Assertions.assertEquals(List.of(), ManyInputFiles.liveDigestThreads());
        Assertions.assertTrue(resolved.get() <= 1 + ParallelDigestReader.WORKERS,
                () -> "resolved " + resolved.get());
    }

    @Test
    void closeStopsAWorkerThatSwallowsTheInterrupt(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        var release = new CountDownLatch(1);
        ProjectIndexPathResolver swallowing = path -> {
            if (!"0.sql".equals(path.relativePath())) {
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    // Drops the interrupt, as code that does not restore it would.
                }
            }
            return files.resolver().resolve(path);
        };

        try {
            long start = System.nanoTime();
            try (var reader = new ParallelDigestReader(files.current(),
                    swallowing, () -> false)) {
                reader.sha256(files.current().getFirst());
            }
            long closeMillis = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - start);

            Assertions.assertEquals(List.of(),
                    ManyInputFiles.liveDigestThreads());
            Assertions.assertTrue(closeMillis < 5_000,
                    () -> "close took " + closeMillis + " ms");
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellationEndsAWaitForADigestNoWorkerWillProduce(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        var taken = new CountDownLatch(ParallelDigestReader.WORKERS);
        var never = new CountDownLatch(1);
        ProjectIndexPathResolver stuck = path -> {
            taken.countDown();
            try {
                never.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return files.resolver().resolve(path);
        };
        var cancelled = new AtomicBoolean();
        var callerThread = new AtomicReference<Thread>();
        // two polls by the caller mean it has already waited one slice
        var callerPolls = new CountDownLatch(2);
        BooleanSupplier observed = () -> {
            // read before signalling: the poll that completes the count must
            // not see the cancellation its own signal lets the test set
            boolean value = cancelled.get();
            if (Thread.currentThread() == callerThread.get()) {
                callerPolls.countDown();
            }
            return value;
        };
        var caller = Executors.newSingleThreadExecutor();
        try (var reader = new ParallelDigestReader(files.current(), stuck,
                observed)) {
            Assertions.assertTrue(taken.await(10, TimeUnit.SECONDS),
                    "fixture sanity check: every worker must be stuck on its first file");
            // the last file waits behind the stuck workers, so its digest never arrives
            Future<byte[]> waiting = caller.submit(() -> {
                callerThread.set(Thread.currentThread());
                return reader.sha256(files.current().getLast());
            });
            Assertions.assertTrue(callerPolls.await(10, TimeUnit.SECONDS),
                    "the caller must keep checking for cancellation while it waits");
            cancelled.set(true);

            var thrown = Assertions.assertThrows(ExecutionException.class,
                    () -> waiting.get(5, TimeUnit.SECONDS),
                    "a cancelled comparison must stop waiting for the digest");
            Assertions.assertInstanceOf(InterruptedException.class, thrown.getCause());
        } finally {
            never.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void aSmallPlanUsesNoWorkers(@TempDir Path temp) throws Exception {
        int count = ParallelDigestReader.MIN_PLANNED_FILES - 1;
        var files = ManyInputFiles.write(temp, count);
        Map<String, String> readers = new ConcurrentHashMap<>();

        try (var reader = new ParallelDigestReader(files.current(),
                recording(files, readers), () -> false)) {
            for (int i = 0; i < count; i++) {
                Assertions.assertArrayEquals(
                        ManyInputFiles.sha256(files.content(i)),
                        reader.sha256(files.current().get(i)), "File " + i);
            }
        }

        Assertions.assertEquals(count, readers.size());
        Assertions.assertEquals(List.of(Thread.currentThread().getName()),
                readers.values().stream().distinct().toList());
    }

    private static ProjectIndexPathResolver recording(ManyInputFiles files,
            Map<String, String> readers) {
        return path -> {
            readers.put(path.relativePath(), Thread.currentThread().getName());
            return files.resolver().resolve(path);
        };
    }
}
