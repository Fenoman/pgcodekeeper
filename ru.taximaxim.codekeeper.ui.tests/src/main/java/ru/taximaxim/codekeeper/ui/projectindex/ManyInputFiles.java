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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import ru.taximaxim.codekeeper.ui.projectindex.ProjectIndexWarmValidator.CurrentFile;

/**
 * A project of many small SQL files with distinct contents, for tests of
 * digest reading that is spread over worker threads.
 */
public final class ManyInputFiles {

    /** Name prefix of the threads that read project inputs ahead of their consumer. */
    public static final String DIGEST_THREAD_PREFIX = "pgCodeKeeper input digest";

    private final Path project;
    private final List<CurrentFile> current;
    private final List<String> contents;

    private ManyInputFiles(Path project, List<CurrentFile> current,
            List<String> contents) {
        this.project = project;
        this.current = current;
        this.contents = contents;
    }

    /**
     * Writes {@code count} files named {@code <i>.sql} with different sizes
     * and inspects them in that order.
     */
    public static ManyInputFiles write(Path temp, int count) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        List<Path> paths = new ArrayList<>(count);
        List<String> contents = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String content = ("SELECT " + i + ";\n").repeat(1 + i % 7);
            Path path = project.resolve(i + ".sql");
            Files.writeString(path, content);
            paths.add(path);
            contents.add(content);
        }
        return new ManyInputFiles(project,
                ProjectIndexFiles.inspect(paths, project, library, path -> 1),
                List.copyOf(contents));
    }

    public List<CurrentFile> current() {
        return current;
    }

    public String content(int index) {
        return contents.get(index);
    }

    public Path file(int index) {
        return project.resolve(index + ".sql");
    }

    public ProjectIndexPathResolver resolver() {
        return path -> project.resolve(path.relativePath()).toString();
    }

    /**
     * A resolver that records the name of every thread resolving a path and
     * holds each thread at its first path until a second thread arrives, at
     * most five seconds. A single reading thread therefore records one name
     * after one timeout, while two workers always both show up.
     */
    public ProjectIndexPathResolver rendezvousResolver(Set<String> threads) {
        var arrived = new CountDownLatch(2);
        return path -> {
            if (threads.add(Thread.currentThread().getName())) {
                arrived.countDown();
                try {
                    arrived.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            return project.resolve(path.relativePath()).toString();
        };
    }

    /** Live threads whose name starts with {@link #DIGEST_THREAD_PREFIX}. */
    public static List<String> liveDigestThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith(DIGEST_THREAD_PREFIX))
                .toList();
    }

    public static long digestThreadCount(Set<String> threads) {
        return threads.stream()
                .filter(name -> name.startsWith(DIGEST_THREAD_PREFIX))
                .count();
    }

    public static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }
}
