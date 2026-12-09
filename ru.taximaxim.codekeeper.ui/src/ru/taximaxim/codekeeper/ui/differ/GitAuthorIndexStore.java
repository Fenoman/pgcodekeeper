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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.CRC32;

import ru.taximaxim.codekeeper.ui.Activator;

/**
 * Bounded persistent store of Git author indexes, several HEADs per key.
 *
 * <p>Key. The real path of the {@code .git} directory and the project prefix
 * inside the work tree. Each key owns one file named
 * {@code sha256(repository + "\n" + prefix) + ".v2.bin"}.
 *
 * <p>Snapshots. A file keeps up to {@link #MAX_SNAPSHOTS} indexes, one per
 * HEAD, the most recently used first. A snapshot is used when it is stored
 * and when a lookup finds it. Storing a HEAD that is already there replaces it
 * and moves it first. Storing a new HEAD evicts the least recently used one
 * when the file is full. A lookup does not rewrite the file: the order of use
 * is kept in memory and applied by the next store of the key.
 *
 * <p>Memory. Only the most recently used snapshot of a key stays on the heap,
 * for at most {@code maxMemoryRepositories} keys. The other snapshots are read
 * from disk on demand.
 *
 * <p>File format. A header of magic, version, payload length and CRC32 of the
 * payload. The payload holds the repository and the prefix, a table of
 * authors, the sorted union of the paths of all snapshots, the snapshot count
 * and every snapshot as its head and its entries of path index, author index
 * and commit time. A file that breaks any of these rules reads as no
 * snapshots.
 *
 * <p>Limits. A store is refused without writing when the new index alone
 * exceeds {@code maxEntries} paths or {@code maxFileBytes}. Older snapshots
 * are dropped, least recently used first, until the union of the paths and
 * the file fit.
 */
final class GitAuthorIndexStore {

    static final int MAX_ENTRIES = 100_000;
    static final long MAX_FILE_BYTES = 32L << 20;
    static final int MAX_MEMORY_REPOSITORIES = 4;
    static final int MAX_SNAPSHOTS = 4;

    private static final int MAGIC = 0x50474341;
    private static final int VERSION = 2;
    private static final int HEADER_BYTES =
            3 * Integer.BYTES + Long.BYTES;
    private static final int MAX_STRING_BYTES = 1 << 20;
    private static final int PUBLICATION_MOVE_ATTEMPTS = 3;
    private static final long PUBLICATION_MOVE_BACKOFF_MILLIS = 10L;
    private static final boolean RETRY_PUBLICATION_RENAME =
            retriesPublicationRename(
                    System.getProperty("os.name", "")); //$NON-NLS-1$ //$NON-NLS-2$
    private static final int IO_LOCK_COUNT = 32;
    private static final Object[] IO_LOCKS = new Object[IO_LOCK_COUNT];
    private static final Object WORKSPACE_LOCK = new Object();
    private static volatile GitAuthorIndexStore workspaceStore;

    static {
        for (int i = 0; i < IO_LOCKS.length; i++) {
            IO_LOCKS[i] = new Object();
        }
    }

    private final Path cacheDirectory;
    private final int maxEntries;
    private final long maxFileBytes;
    private final int maxMemoryRepositories;
    private final LinkedHashMap<String, GitAuthorIndex> memory =
            new LinkedHashMap<>(8, 0.75F, true);
    private final Map<String, Deque<String>> usedHeads = new HashMap<>();

    GitAuthorIndexStore(Path cacheDirectory) {
        this(cacheDirectory, MAX_ENTRIES, MAX_FILE_BYTES,
                MAX_MEMORY_REPOSITORIES);
    }

    GitAuthorIndexStore(Path cacheDirectory, int maxEntries, long maxFileBytes,
            int maxMemoryRepositories) {
        this.cacheDirectory = Objects.requireNonNull(cacheDirectory,
                "cacheDirectory").toAbsolutePath().normalize(); //$NON-NLS-1$
        if (maxEntries < 1) {
            throw new IllegalArgumentException(
                    "maxEntries must be positive"); //$NON-NLS-1$
        }
        if (maxFileBytes <= HEADER_BYTES || maxFileBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "maxFileBytes is out of range"); //$NON-NLS-1$
        }
        if (maxMemoryRepositories < 1) {
            throw new IllegalArgumentException(
                    "maxMemoryRepositories must be positive"); //$NON-NLS-1$
        }
        this.maxEntries = maxEntries;
        this.maxFileBytes = maxFileBytes;
        this.maxMemoryRepositories = maxMemoryRepositories;
    }

    /**
     * Returns the store in the state location of the UI plug-in, or null
     * when the plug-in is not running.
     */
    static GitAuthorIndexStore workspaceStore() {
        try {
            Activator plugin = Activator.getDefault();
            if (plugin == null) {
                return null;
            }
            Path directory = Path.of(plugin.getStateLocation().toOSString())
                    .resolve("git-author-cache") //$NON-NLS-1$
                    .toAbsolutePath().normalize();
            GitAuthorIndexStore current = workspaceStore;
            if (current != null
                    && current.cacheDirectory.equals(directory)) {
                return current;
            }
            synchronized (WORKSPACE_LOCK) {
                current = workspaceStore;
                if (current == null
                        || !current.cacheDirectory.equals(directory)) {
                    current = new GitAuthorIndexStore(directory);
                    workspaceStore = current;
                }
                return current;
            }
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Returns the snapshot of the given HEAD, or null when the key has none.
     * A snapshot read from disk becomes the one kept in memory for the key.
     */
    Hit exact(Path gitDirectory, String prefix, String head) {
        Objects.requireNonNull(head, "head"); //$NON-NLS-1$
        Key key = key(gitDirectory, prefix);
        if (key == null) {
            return null;
        }
        synchronized (ioLock(key)) {
            GitAuthorIndex remembered = memoryIndex(key);
            if (remembered != null && head.equals(remembered.head())) {
                return new Hit(remembered, true);
            }
            for (GitAuthorIndex snapshot : read(key)) {
                if (head.equals(snapshot.head())) {
                    remember(key, snapshot);
                    return new Hit(snapshot, false);
                }
            }
            return null;
        }
    }

    /**
     * Returns every snapshot of the key in the order of the file, the most
     * recently used as of the last store first, or
     * an empty list when the file is missing or invalid.
     */
    List<GitAuthorIndex> snapshots(Path gitDirectory, String prefix) {
        Key key = key(gitDirectory, prefix);
        if (key == null) {
            return List.of();
        }
        synchronized (ioLock(key)) {
            return read(key);
        }
    }

    /**
     * Stores the index as the first snapshot of the key and removes the
     * version 1 file of the repository. Returns false and writes nothing when
     * the index does not fit the limits or the file cannot be written.
     */
    boolean store(Path gitDirectory, String prefix, GitAuthorIndex index) {
        Objects.requireNonNull(index, "index"); //$NON-NLS-1$
        if (index.size() > maxEntries) {
            return false;
        }
        Key key = key(gitDirectory, prefix);
        if (key == null) {
            return false;
        }
        synchronized (ioLock(key)) {
            List<GitAuthorIndex> kept = new ArrayList<>(MAX_SNAPSHOTS);
            kept.add(index);
            List<GitAuthorIndex> stored = new ArrayList<>(read(key));
            List<String> used = usedHeads(key);
            stored.sort(Comparator.comparingInt(snapshot -> {
                int rank = used.indexOf(snapshot.head());
                return rank < 0 ? MAX_SNAPSHOTS : rank;
            }));
            for (GitAuthorIndex previous : stored) {
                if (kept.size() == MAX_SNAPSHOTS) {
                    break;
                }
                if (!previous.head().equals(index.head())) {
                    kept.add(previous);
                }
            }

            byte[] payload = null;
            while (payload == null && !kept.isEmpty()) {
                payload = encode(key, kept);
                if (payload == null) {
                    kept.remove(kept.size() - 1);
                }
            }
            if (payload == null || !write(cacheFile(key), payload)) {
                return false;
            }
            deleteLegacyFile(key);
            remember(key, index);
            return true;
        }
    }

    Path cacheFile(Path gitDirectory, String prefix) {
        Objects.requireNonNull(gitDirectory, "gitDirectory"); //$NON-NLS-1$
        Objects.requireNonNull(prefix, "prefix"); //$NON-NLS-1$
        String repository;
        try {
            repository = canonicalRepository(gitDirectory);
        } catch (IOException ex) {
            repository = gitDirectory.toAbsolutePath().normalize().toString();
        }
        return cacheFile(new Key(repository, prefix));
    }

    synchronized int inMemoryRepositoryCount() {
        return memory.size();
    }

    int maxEntries() {
        return maxEntries;
    }

    private byte[] encode(Key key, List<GitAuthorIndex> snapshots) {
        Set<String> union = new HashSet<>();
        for (GitAuthorIndex snapshot : snapshots) {
            for (int i = 0; i < snapshot.size(); i++) {
                union.add(snapshot.path(i));
            }
            if (union.size() > maxEntries) {
                return null;
            }
        }
        String[] paths = union.toArray(String[]::new);
        Arrays.sort(paths);
        Map<String, Integer> authorSlots = new LinkedHashMap<>();
        for (GitAuthorIndex snapshot : snapshots) {
            for (int i = 0; i < snapshot.size(); i++) {
                authorSlots.putIfAbsent(snapshot.author(i), authorSlots.size());
            }
        }

        long maxPayloadBytes = maxFileBytes - HEADER_BYTES;
        var bytes = new ByteArrayOutputStream();
        var output = new DataOutputStream(bytes);
        try {
            writeString(output, key.repository());
            writeString(output, key.prefix());
            output.writeInt(authorSlots.size());
            for (String author : authorSlots.keySet()) {
                writeString(output, author);
                if (output.size() > maxPayloadBytes) {
                    return null;
                }
            }
            output.writeInt(paths.length);
            for (String path : paths) {
                writeString(output, path);
                if (output.size() > maxPayloadBytes) {
                    return null;
                }
            }
            output.writeInt(snapshots.size());
            for (GitAuthorIndex snapshot : snapshots) {
                writeString(output, snapshot.head());
                output.writeInt(snapshot.size());
                int pathIndex = 0;
                for (int i = 0; i < snapshot.size(); i++) {
                    String path = snapshot.path(i);
                    while (!paths[pathIndex].equals(path)) {
                        pathIndex++;
                    }
                    output.writeInt(pathIndex);
                    output.writeInt(authorSlots.get(snapshot.author(i)));
                    output.writeInt(snapshot.commitTime(i));
                }
                if (output.size() > maxPayloadBytes) {
                    return null;
                }
            }
            output.flush();
        } catch (IOException ex) {
            return null;
        }
        return bytes.toByteArray();
    }

    private List<GitAuthorIndex> read(Key key) {
        Path file = cacheFile(key);
        byte[] data;
        try {
            long fileSize = Files.size(file);
            if (fileSize < HEADER_BYTES || fileSize > maxFileBytes) {
                return List.of();
            }
            try (InputStream input = Files.newInputStream(file)) {
                data = input.readNBytes((int) maxFileBytes + 1);
            }
        } catch (IOException | RuntimeException ex) {
            return List.of();
        }
        try {
            return decode(key, data);
        } catch (IOException | RuntimeException ex) {
            return List.of();
        }
    }

    private List<GitAuthorIndex> decode(Key key, byte[] data)
            throws IOException {
        if (data.length < HEADER_BYTES || data.length > maxFileBytes) {
            throw new IOException("Invalid Git author index size"); //$NON-NLS-1$
        }
        ByteBuffer input = ByteBuffer.wrap(data);
        if (input.getInt() != MAGIC || input.getInt() != VERSION
                || input.getInt() != data.length - HEADER_BYTES) {
            throw new IOException("Unsupported Git author index header"); //$NON-NLS-1$
        }
        long expectedChecksum = input.getLong();
        var checksum = new CRC32();
        checksum.update(data, HEADER_BYTES, data.length - HEADER_BYTES);
        if (checksum.getValue() != expectedChecksum) {
            throw new IOException("Git author index checksum mismatch"); //$NON-NLS-1$
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        if (!key.repository().equals(readString(input, decoder))
                || !key.prefix().equals(readString(input, decoder))) {
            throw new IOException("Git author index of another key"); //$NON-NLS-1$
        }

        String[] authors = new String[readCount(input, maxEntries)];
        for (int i = 0; i < authors.length; i++) {
            authors[i] = readText(input, decoder);
        }
        String[] paths = new String[readCount(input, maxEntries)];
        for (int i = 0; i < paths.length; i++) {
            paths[i] = readText(input, decoder);
            if (i > 0 && paths[i - 1].compareTo(paths[i]) >= 0) {
                throw new IOException("Unsorted Git author index paths"); //$NON-NLS-1$
            }
        }

        int snapshotCount = input.getInt();
        if (snapshotCount < 1 || snapshotCount > MAX_SNAPSHOTS) {
            throw new IOException("Invalid Git author index snapshot count"); //$NON-NLS-1$
        }
        List<GitAuthorIndex> snapshots = new ArrayList<>(snapshotCount);
        Set<String> heads = new HashSet<>();
        for (int s = 0; s < snapshotCount; s++) {
            String head = readText(input, decoder);
            if (!heads.add(head)) {
                throw new IOException("Duplicate Git author index head"); //$NON-NLS-1$
            }
            int entryCount = readCount(input, paths.length);
            String[] snapshotPaths = new String[entryCount];
            int[] authorIndexes = new int[entryCount];
            int[] commitTimes = new int[entryCount];
            int previousPath = -1;
            for (int i = 0; i < entryCount; i++) {
                int pathIndex = input.getInt();
                int authorIndex = input.getInt();
                if (pathIndex <= previousPath || pathIndex >= paths.length
                        || authorIndex < 0 || authorIndex >= authors.length) {
                    throw new IOException("Invalid Git author index entry"); //$NON-NLS-1$
                }
                previousPath = pathIndex;
                snapshotPaths[i] = paths[pathIndex];
                authorIndexes[i] = authorIndex;
                commitTimes[i] = input.getInt();
            }
            snapshots.add(GitAuthorIndex.ofValidated(head, snapshotPaths,
                    authors, authorIndexes, commitTimes));
        }
        if (input.hasRemaining()) {
            throw new IOException("Trailing bytes in Git author index"); //$NON-NLS-1$
        }
        return Collections.unmodifiableList(snapshots);
    }

    private boolean write(Path target, byte[] payload) {
        Path temporary = null;
        try {
            Files.createDirectories(cacheDirectory);
            temporary = Files.createTempFile(cacheDirectory,
                    target.getFileName().toString(), ".tmp"); //$NON-NLS-1$
            var checksum = new CRC32();
            checksum.update(payload);
            byte[] header = ByteBuffer.allocate(HEADER_BYTES)
                    .putInt(MAGIC)
                    .putInt(VERSION)
                    .putInt(payload.length)
                    .putLong(checksum.getValue())
                    .array();
            try (OutputStream output = Files.newOutputStream(temporary,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                output.write(header);
                output.write(payload);
            }

            Path source = temporary;
            try {
                moveWithBoundedRetry(() -> Files.move(source, target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING));
            } catch (AtomicMoveNotSupportedException ex) {
                moveWithBoundedRetry(() -> Files.move(source, target,
                        StandardCopyOption.REPLACE_EXISTING));
            }
            temporary = null;
            return true;
        } catch (IOException | RuntimeException ex) {
            return false;
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ex) {
                    // A stale temporary file is never used for lookup.
                }
            }
        }
    }

    private void deleteLegacyFile(Key key) {
        try {
            Files.deleteIfExists(cacheDirectory.resolve(
                    sha256(key.repository()) + ".bin")); //$NON-NLS-1$
        } catch (IOException | RuntimeException ex) {
            // A leftover version 1 file is never read.
        }
    }

    @FunctionalInterface
    private interface FileMove {
        void move() throws IOException;
    }

    /**
     * Reports whether cache publication renames should absorb short-lived
     * access denials. Windows antivirus scanners and search indexers open a
     * freshly written file for a few milliseconds, which makes an otherwise
     * valid rename fail with {@link AccessDeniedException}.
     */
    static boolean retriesPublicationRename(String osName) {
        return Objects.requireNonNull(osName, "osName") //$NON-NLS-1$
                .toLowerCase(Locale.ROOT).startsWith("windows"); //$NON-NLS-1$
    }

    /**
     * Runs a cache publication rename with a bounded retry. The failure of the
     * last attempt is propagated unchanged, so the caller still discards the
     * cache file instead of publishing a partial one.
     */
    private static void moveWithBoundedRetry(FileMove move) throws IOException {
        for (int attempt = 1;; attempt++) {
            try {
                move.move();
                return;
            } catch (AccessDeniedException ex) {
                if (!RETRY_PUBLICATION_RENAME
                        || attempt >= PUBLICATION_MOVE_ATTEMPTS) {
                    throw ex;
                }
                try {
                    Thread.sleep(PUBLICATION_MOVE_BACKOFF_MILLIS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    ex.addSuppressed(interrupted);
                    throw ex;
                }
            }
        }
    }

    private synchronized GitAuthorIndex memoryIndex(Key key) {
        return memory.get(key.id());
    }

    /**
     * Keeps the snapshot as the one held in memory for the key and marks its
     * HEAD as the most recently used. A snapshot held in memory is always the
     * most recently used one of its key, so a lookup served from memory does
     * not change the order.
     */
    private synchronized void remember(Key key, GitAuthorIndex index) {
        memory.put(key.id(), index);
        Deque<String> heads = usedHeads.computeIfAbsent(key.id(),
                id -> new ArrayDeque<>(MAX_SNAPSHOTS + 1));
        heads.remove(index.head());
        heads.addFirst(index.head());
        while (heads.size() > MAX_SNAPSHOTS) {
            heads.removeLast();
        }
        while (memory.size() > maxMemoryRepositories) {
            String eldest = memory.keySet().iterator().next();
            memory.remove(eldest);
            usedHeads.remove(eldest);
        }
    }

    private synchronized List<String> usedHeads(Key key) {
        Deque<String> heads = usedHeads.get(key.id());
        return heads == null ? List.of() : List.copyOf(heads);
    }

    private Path cacheFile(Key key) {
        return cacheDirectory.resolve(sha256(key.id()) + ".v2.bin"); //$NON-NLS-1$
    }

    private static Key key(Path gitDirectory, String prefix) {
        Objects.requireNonNull(gitDirectory, "gitDirectory"); //$NON-NLS-1$
        Objects.requireNonNull(prefix, "prefix"); //$NON-NLS-1$
        try {
            return new Key(canonicalRepository(gitDirectory), prefix);
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    private static String canonicalRepository(Path gitDirectory)
            throws IOException {
        return gitDirectory.toRealPath().toString();
    }

    private static Object ioLock(Key key) {
        return IO_LOCKS[(key.id().hashCode() & Integer.MAX_VALUE)
                % IO_LOCKS.length];
    }

    private static int readCount(ByteBuffer input, int limit)
            throws IOException {
        int count = input.getInt();
        if (count < 0 || count > limit
                || count > input.remaining() / Integer.BYTES) {
            throw new IOException("Invalid Git author index count"); //$NON-NLS-1$
        }
        return count;
    }

    private static void writeString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING_BYTES) {
            throw new IOException("Git author index string is too large"); //$NON-NLS-1$
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String readText(ByteBuffer input, CharsetDecoder decoder)
            throws IOException {
        String value = readString(input, decoder);
        if (value.isEmpty()) {
            throw new IOException("Empty Git author index string"); //$NON-NLS-1$
        }
        return value;
    }

    private static String readString(ByteBuffer input, CharsetDecoder decoder)
            throws IOException {
        int length = input.getInt();
        if (length < 0 || length > MAX_STRING_BYTES
                || length > input.remaining()) {
            throw new IOException("Invalid Git author index string"); //$NON-NLS-1$
        }
        ByteBuffer bytes = input.slice(input.position(), length);
        input.position(input.position() + length);
        try {
            return decoder.decode(bytes).toString();
        } catch (CharacterCodingException ex) {
            throw new IOException("Invalid UTF-8 in Git author index", ex); //$NON-NLS-1$
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest
                    .getInstance("SHA-256") //$NON-NLS-1$
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex); //$NON-NLS-1$
        }
    }

    record Hit(GitAuthorIndex index, boolean fromMemory) {
    }

    private record Key(String repository, String prefix) {

        String id() {
            return repository + "\n" + prefix; //$NON-NLS-1$
        }
    }
}
