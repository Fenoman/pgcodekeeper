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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndex.Attribution;

class GitAuthorIndexStoreTest {

    private static final String HEAD_A = "a".repeat(40);
    private static final String HEAD_B = "b".repeat(40);
    private static final String HEAD_C = "c".repeat(40);
    private static final String HEAD_D = "d".repeat(40);
    private static final String HEAD_E = "e".repeat(40);

    @TempDir
    Path temporary;

    @Test
    void sameHeadSurvivesStoreRestart() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");

        assertTrue(new GitAuthorIndexStore(cacheRoot).store(git, "",
                index(HEAD_A, Map.of("a.sql", new Attribution("Alice", 100)))));

        GitAuthorIndexStore restarted = new GitAuthorIndexStore(cacheRoot);
        GitAuthorIndexStore.Hit hit = restarted.exact(git, "", HEAD_A);
        assertNotNull(hit);
        assertEquals(new Attribution("Alice", 100), hit.index().get("a.sql"));
        assertFalse(hit.fromMemory());
        assertTrue(Pattern.matches("[0-9a-f]{64}\\.v2\\.bin",
                restarted.cacheFile(git, "").getFileName().toString()));
    }

    @Test
    void entriesAuthorsAndCommitTimesRoundTrip() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        Map<String, Attribution> entries = new LinkedHashMap<>();
        entries.put("SCHEMA/app/TABLE/t.sql", new Attribution("Alice", 100));
        entries.put("Scripts/Логическая репликация/Стенд двух.sh",
                new Attribution("Борис", 200));
        entries.put("SCHEMA/app/FUNCTION/f.sql", new Attribution("Alice", 300));

        assertTrue(new GitAuthorIndexStore(cacheRoot).store(git, "",
                index(HEAD_A, entries)));

        GitAuthorIndex restored = new GitAuthorIndexStore(cacheRoot)
                .exact(git, "", HEAD_A).index();
        assertEquals(HEAD_A, restored.head());
        assertEquals(3, restored.size());
        assertEquals(entries, restored.entries());
    }

    @Test
    void anIndexWithoutEntriesRoundTrips() throws Exception {
        // a project whose files are all untracked yet still has a HEAD to key it by
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");

        assertTrue(new GitAuthorIndexStore(cacheRoot).store(git, "",
                index(HEAD_A, Map.of())));

        GitAuthorIndexStore.Hit hit = new GitAuthorIndexStore(cacheRoot).exact(git, "", HEAD_A);
        assertNotNull(hit, "an empty index must be served from the file, not rebuilt");
        assertEquals(HEAD_A, hit.index().head());
        assertEquals(0, hit.index().size());
        assertEquals(Map.of(), hit.index().entries());
    }

    @Test
    void fifthHeadEvictsOldestSnapshot() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);

        for (String head : List.of(HEAD_A, HEAD_B, HEAD_C, HEAD_D, HEAD_E)) {
            assertTrue(store.store(git, "", single(head, head + ".sql")));
        }

        GitAuthorIndexStore restarted = new GitAuthorIndexStore(cacheRoot);
        assertEquals(List.of(HEAD_E, HEAD_D, HEAD_C, HEAD_B),
                heads(restarted.snapshots(git, "")));
        assertNull(restarted.exact(git, "", HEAD_A));
    }

    @Test
    void fifthHeadEvictsLeastRecentlyUsedSnapshot() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);
        for (String head : List.of(HEAD_A, HEAD_B, HEAD_C, HEAD_D)) {
            assertTrue(store.store(git, "", single(head, head + ".sql")));
        }

        GitAuthorIndexStore restarted = new GitAuthorIndexStore(cacheRoot);
        assertNotNull(restarted.exact(git, "", HEAD_A));
        assertNotNull(restarted.exact(git, "", HEAD_B));
        assertTrue(restarted.store(git, "", single(HEAD_E, "e.sql")));

        GitAuthorIndexStore reopened = new GitAuthorIndexStore(cacheRoot);
        assertEquals(List.of(HEAD_E, HEAD_B, HEAD_A, HEAD_D),
                heads(reopened.snapshots(git, "")));
        assertNull(reopened.exact(git, "", HEAD_C));
    }

    @Test
    void restoringExistingHeadMovesItFirstWithoutDuplicate() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);

        assertTrue(store.store(git, "", single(HEAD_A, "first.sql")));
        assertTrue(store.store(git, "", single(HEAD_B, "second.sql")));
        assertTrue(store.store(git, "", single(HEAD_A, "third.sql")));

        List<GitAuthorIndex> snapshots = new GitAuthorIndexStore(cacheRoot)
                .snapshots(git, "");
        assertEquals(List.of(HEAD_A, HEAD_B), heads(snapshots));
        assertNotNull(snapshots.get(0).get("third.sql"));
        assertNull(snapshots.get(0).get("first.sql"));
    }

    @Test
    void prefixesAreSeparateKeys() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);

        assertTrue(store.store(git, "", single(HEAD_A, "root.sql")));
        assertTrue(store.store(git, "db", single(HEAD_B, "db/nested.sql")));

        GitAuthorIndexStore restarted = new GitAuthorIndexStore(cacheRoot);
        assertNull(restarted.exact(git, "db", HEAD_A));
        assertNotNull(restarted.exact(git, "db", HEAD_B));
        assertNotNull(restarted.exact(git, "", HEAD_A));
        assertNotEquals(restarted.cacheFile(git, ""),
                restarted.cacheFile(git, "db"));
    }

    @Test
    void legacyVersionOneFileIsRemovedOnStore() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        Files.createDirectories(cacheRoot);
        Path legacy = cacheRoot.resolve(sha256(git.toRealPath().toString())
                + ".bin");
        Files.write(legacy, new byte[] { 0x50, 0x47, 0x43, 0x41, 0, 0, 0, 1 });
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);

        assertTrue(store.snapshots(git, "").isEmpty());
        assertTrue(store.store(git, "", single(HEAD_A, "object.sql")));

        assertFalse(Files.exists(legacy));
        assertTrue(Files.exists(store.cacheFile(git, "")));
    }

    @Test
    void corruptTruncatedOversizedAndUnsupportedFilesAreReplaceable()
            throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore initial = new GitAuthorIndexStore(cacheRoot);
        assertTrue(initial.store(git, "", single(HEAD_A, "object.sql")));
        Path cacheFile = initial.cacheFile(git, "");
        byte[] valid = Files.readAllBytes(cacheFile);

        byte[][] invalidPayloads = {
                { 1, 2, 3, 4 },
                Arrays.copyOf(valid, valid.length - 1),
                unsupportedVersion(valid)
        };
        for (byte[] invalid : invalidPayloads) {
            Files.write(cacheFile, invalid);
            assertReplaceable(cacheRoot, git);
        }

        try (FileChannel channel = FileChannel.open(cacheFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            channel.position(GitAuthorIndexStore.MAX_FILE_BYTES);
            channel.write(ByteBuffer.wrap(new byte[] { 1 }));
        }
        assertReplaceable(cacheRoot, git);
    }

    @Test
    void failedIoStoresNothing() throws Exception {
        Path cacheRoot = temporary.resolve("not-a-directory");
        Files.writeString(cacheRoot, "occupied");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);

        assertFalse(store.store(git, "", single(HEAD_A, "object.sql")));
        assertNull(store.exact(git, "", HEAD_A));

        Files.delete(cacheRoot);
        assertTrue(store.store(git, "", single(HEAD_A, "object.sql")));
        assertNotNull(new GitAuthorIndexStore(cacheRoot)
                .exact(git, "", HEAD_A));
    }

    @Test
    void pathLimitRefusesToStore() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot, 3,
                GitAuthorIndexStore.MAX_FILE_BYTES, 2);

        assertFalse(store.store(git, "", numbered(HEAD_A, 4)));
        assertFalse(Files.exists(store.cacheFile(git, "")));
        assertNull(store.exact(git, "", HEAD_A));
    }

    @Test
    void byteLimitRefusesToStore() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot,
                GitAuthorIndexStore.MAX_ENTRIES, 512, 2);

        assertFalse(store.store(git, "", numbered(HEAD_A, 20)));
        assertFalse(Files.exists(store.cacheFile(git, "")));
    }

    @Test
    void memoryKeepsAtMostConfiguredRepositories() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot,
                GitAuthorIndexStore.MAX_ENTRIES,
                GitAuthorIndexStore.MAX_FILE_BYTES, 2);

        for (String name : List.of("one", "two", "three")) {
            assertTrue(store.store(canonicalGitDirectory(name), "",
                    single(HEAD_A, name + ".sql")));
        }

        assertEquals(2, store.inMemoryRepositoryCount());
    }

    @Test
    void concurrentReadersSeeOnlyCompleteSnapshots() throws Exception {
        Path cacheRoot = temporary.resolve("cache");
        Path git = canonicalGitDirectory("repository");
        GitAuthorIndexStore writer = new GitAuthorIndexStore(cacheRoot);
        assertTrue(writer.store(git, "", author(HEAD_A, "author-0")));

        try (var executor = Executors.newFixedThreadPool(5)) {
            Callable<Void> write = () -> {
                for (int i = 1; i <= 100; i++) {
                    assertTrue(writer.store(git, "",
                            author(HEAD_A, "author-" + i)));
                }
                return null;
            };
            Callable<Void> read = () -> {
                for (int i = 0; i < 100; i++) {
                    GitAuthorIndexStore.Hit hit = new GitAuthorIndexStore(
                            cacheRoot).exact(git, "", HEAD_A);
                    assertNotNull(hit);
                    String author = hit.index().get("object.sql").author();
                    assertTrue(author.matches("author-[0-9]+"));
                }
                return null;
            };

            var futures = executor.invokeAll(
                    List.of(write, read, read, read, read));
            for (var future : futures) {
                future.get();
            }
        }
    }

    private void assertReplaceable(Path cacheRoot, Path git) {
        GitAuthorIndexStore store = new GitAuthorIndexStore(cacheRoot);
        assertTrue(store.snapshots(git, "").isEmpty());
        assertTrue(store.store(git, "", author(HEAD_A, "Replacement")));
        assertEquals("Replacement", new GitAuthorIndexStore(cacheRoot)
                .exact(git, "", HEAD_A).index().get("object.sql").author());
    }

    private Path canonicalGitDirectory(String name) throws IOException {
        return Files.createDirectories(temporary.resolve(name).resolve(".git"))
                .toRealPath();
    }

    private static GitAuthorIndex index(String head,
            Map<String, Attribution> entries) {
        return GitAuthorIndex.of(head, entries);
    }

    private static GitAuthorIndex single(String head, String path) {
        return index(head, Map.of(path, new Attribution("Alice", 100)));
    }

    private static GitAuthorIndex author(String head, String author) {
        return index(head, Map.of("object.sql", new Attribution(author, 100)));
    }

    private static GitAuthorIndex numbered(String head, int count) {
        Map<String, Attribution> entries = new LinkedHashMap<>();
        IntStream.range(0, count).forEach(i -> entries.put(
                "SCHEMA/app/TABLE/table_" + i + ".sql",
                new Attribution("author-" + i, 100 + i)));
        return index(head, entries);
    }

    private static List<String> heads(List<GitAuthorIndex> snapshots) {
        return snapshots.stream().map(GitAuthorIndex::head).toList();
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] unsupportedVersion(byte[] valid) {
        byte[] unsupported = valid.clone();
        ByteBuffer.wrap(unsupported).putInt(Integer.BYTES, Integer.MAX_VALUE);
        return unsupported;
    }
}
