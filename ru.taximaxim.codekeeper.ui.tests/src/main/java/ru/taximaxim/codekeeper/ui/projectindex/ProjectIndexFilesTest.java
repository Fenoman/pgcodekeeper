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
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pgcodekeeper.core.database.api.loader.ProjectInputFingerprint;

class ProjectIndexFilesTest {

    @Test
    void createsStampsFromCompleteCapturedFingerprints(
            @TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(
                temp.resolve("project"));
        Path library = Files.createDirectories(
                temp.resolve("library"));
        Path first = write(
                project.resolve("SCHEMA/app/first.sql"),
                "first");
        Path second = write(
                library.resolve("lib/second.sql"),
                "second");
        var current = ProjectIndexFiles.inspect(
                List.of(first, second), project, library,
                path -> path.origin()
                        == IndexPathOrigin.PROJECT ? 11 : 22);
        var resolver = (ProjectIndexPathResolver) path ->
                (path.origin() == IndexPathOrigin.PROJECT
                        ? project : library)
                                .resolve(path.relativePath())
                                .toString();
        var captured = List.of(
                fingerprint(second, "second"),
                fingerprint(first, "first"));

        var stamps = ProjectIndexFiles
                .stampsFromCapturedFingerprints(
                        current, captured, resolver);

        Assertions.assertTrue(stamps.isPresent());
        Assertions.assertEquals(2, stamps.orElseThrow().size());
        Assertions.assertArrayEquals(sha256("first"),
                stamps.orElseThrow().getFirst()
                        .contentSha256());
        Assertions.assertArrayEquals(sha256("second"),
                stamps.orElseThrow().get(1)
                        .contentSha256());
    }

    @Test
    void incompleteOrMismatchedCaptureRequiresReread(
            @TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(
                temp.resolve("project"));
        Path library = Files.createDirectories(
                temp.resolve("library"));
        Path first = write(project.resolve("first.sql"),
                "first");
        Path extra = write(project.resolve("extra.sql"),
                "extra");
        var current = ProjectIndexFiles.inspect(
                List.of(first), project, library, path -> 1);
        var resolver = (ProjectIndexPathResolver) path ->
                project.resolve(path.relativePath()).toString();
        var valid = fingerprint(first, "first");

        Assertions.assertTrue(ProjectIndexFiles
                .stampsFromCapturedFingerprints(
                        current, List.of(), resolver)
                .isEmpty());
        Assertions.assertTrue(ProjectIndexFiles
                .stampsFromCapturedFingerprints(
                        current, List.of(valid, valid),
                        resolver)
                .isEmpty());
        Assertions.assertTrue(ProjectIndexFiles
                .stampsFromCapturedFingerprints(
                        current,
                        List.of(valid,
                                fingerprint(extra, "extra")),
                        resolver)
                .isEmpty());
        Assertions.assertTrue(ProjectIndexFiles
                .stampsFromCapturedFingerprints(
                        current,
                        List.of(new ProjectInputFingerprint(
                                first, 99,
                                sha256("first"))),
                        resolver)
                .isEmpty());
    }

    @Test
    void patchedStampsReplaceParsedPathsAndKeepTheRest(
            @TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path kept = write(project.resolve("SCHEMA/app/TABLE/kept.sql"), "kept");
        Path edited = write(project.resolve("SCHEMA/app/TABLE/edited.sql"), "edited text");
        Path added = write(project.resolve("SCHEMA/app/TABLE/added.sql"), "added");
        var resolver = (ProjectIndexPathResolver) path ->
                project.resolve(path.relativePath()).toString();
        var current = ProjectIndexFiles.inspect(
                List.of(added, edited, kept), project, project, path -> 7);
        var keptStamp = new ProjectFileStamp(ref("SCHEMA/app/TABLE/kept.sql"),
                1, 4, 2, sha256("kept"));
        var previous = List.of(
                keptStamp,
                new ProjectFileStamp(ref("SCHEMA/app/TABLE/edited.sql"),
                        1, 6, 2, sha256("edited")),
                new ProjectFileStamp(ref("SCHEMA/app/TABLE/gone.sql"),
                        1, 4, 2, sha256("gone")));

        var stamps = ProjectIndexFiles.patchedStamps(previous, current,
                java.util.Set.of(ref("SCHEMA/app/TABLE/edited.sql"),
                        ref("SCHEMA/app/TABLE/added.sql")),
                List.of(fingerprint(edited, "edited text"),
                        fingerprint(added, "added")),
                resolver).orElseThrow();

        Assertions.assertEquals(current.stream().map(file -> file.path()).toList(),
                stamps.stream().map(ProjectFileStamp::path).toList(),
                "stamps follow the current enumeration");
        var byPath = new java.util.HashMap<IndexPathRef, ProjectFileStamp>();
        stamps.forEach(stamp -> byPath.put(stamp.path(), stamp));
        Assertions.assertEquals(keptStamp, byPath.get(ref("SCHEMA/app/TABLE/kept.sql")),
                "an unparsed path keeps its previous stamp");
        var editedStamp = byPath.get(ref("SCHEMA/app/TABLE/edited.sql"));
        Assertions.assertArrayEquals(sha256("edited text"), editedStamp.contentSha256());
        Assertions.assertEquals(11, editedStamp.size());
        Assertions.assertEquals(7, editedStamp.eclipseModificationStamp());
        Assertions.assertArrayEquals(sha256("added"),
                byPath.get(ref("SCHEMA/app/TABLE/added.sql")).contentSha256());
    }

    @Test
    void patchedStampsRejectAnUnknownCurrentFile(@TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path known = write(project.resolve("known.sql"), "known");
        Path unknown = write(project.resolve("unknown.sql"), "unknown");
        var resolver = (ProjectIndexPathResolver) path ->
                project.resolve(path.relativePath()).toString();
        var current = ProjectIndexFiles.inspect(
                List.of(known, unknown), project, project, path -> 1);
        var previous = List.of(new ProjectFileStamp(ref("known.sql"),
                1, 5, 1, sha256("known")));

        Assertions.assertTrue(ProjectIndexFiles.patchedStamps(previous, current,
                java.util.Set.of(), List.of(), resolver).isEmpty(),
                "a current file that is neither parsed nor previously stamped");
        Assertions.assertTrue(ProjectIndexFiles.patchedStamps(previous, current,
                java.util.Set.of(ref("unknown.sql")), List.of(), resolver).isEmpty(),
                "a parsed file without a fingerprint");
    }

    @Test
    void patchedStampsRejectAnUnusedFingerprint(@TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path known = write(project.resolve("known.sql"), "known");
        Path stray = write(project.resolve("stray.sql"), "stray");
        var resolver = (ProjectIndexPathResolver) path ->
                project.resolve(path.relativePath()).toString();
        var current = ProjectIndexFiles.inspect(
                List.of(known), project, project, path -> 1);
        var previous = List.of(new ProjectFileStamp(ref("known.sql"),
                1, 5, 1, sha256("known")));

        Assertions.assertTrue(ProjectIndexFiles.patchedStamps(previous, current,
                java.util.Set.of(ref("known.sql")),
                List.of(fingerprint(known, "known"), fingerprint(stray, "stray")),
                resolver).isEmpty());
        Assertions.assertTrue(ProjectIndexFiles.patchedStamps(previous, current,
                java.util.Set.of(), List.of(fingerprint(known, "known")),
                resolver).isEmpty(),
                "a fingerprint of a path that was not parsed");
    }

    @Test
    void inspectsBothRootsAndHashesInBoundedOrder(@TempDir Path temp)
            throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        Path first = write(project.resolve("SCHEMA/app/first.sql"), "first");
        Path second = write(library.resolve("lib/second.sql"), "second");

        var current = ProjectIndexFiles.inspect(List.of(first, second),
                project, library, path -> path.origin() == IndexPathOrigin.PROJECT
                        ? 11 : 22);
        var resolver = (ProjectIndexPathResolver) path ->
                (path.origin() == IndexPathOrigin.PROJECT ? project : library)
                        .resolve(path.relativePath()).toString();
        var stamps = ProjectIndexFiles.hashAll(current, resolver, () -> false);

        Assertions.assertEquals(2, current.size());
        Assertions.assertEquals(IndexPathOrigin.PROJECT,
                current.getFirst().path().origin());
        Assertions.assertEquals("SCHEMA/app/first.sql",
                current.getFirst().path().relativePath());
        Assertions.assertEquals(11,
                current.getFirst().eclipseModificationStamp());
        Assertions.assertEquals(IndexPathOrigin.LIBRARY,
                current.get(1).path().origin());
        Assertions.assertEquals(22,
                current.get(1).eclipseModificationStamp());
        Assertions.assertArrayEquals(sha256("first"),
                stamps.getFirst().contentSha256());
        Assertions.assertArrayEquals(sha256("second"),
                stamps.get(1).contentSha256());
    }

    @Test
    void rejectsOutsideAndDuplicateInputs(@TempDir Path temp)
            throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        Path inside = write(project.resolve("a.sql"), "a");
        Path outside = write(temp.resolve("outside.sql"), "outside");

        Assertions.assertThrows(java.io.IOException.class,
                () -> ProjectIndexFiles.inspect(List.of(outside),
                        project, library, path -> 1));
        Assertions.assertThrows(java.io.IOException.class,
                () -> ProjectIndexFiles.inspect(List.of(inside, inside),
                        project, library, path -> 1));
    }

    @Test
    void cancellationFailsClosed(@TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        Path input = write(project.resolve("large.sql"), "x".repeat(200_000));
        var current = ProjectIndexFiles.inspect(List.of(input), project,
                library, path -> 1);
        var cancelled = new AtomicBoolean(true);

        Assertions.assertThrows(InterruptedException.class,
                () -> ProjectIndexFiles.hashAll(current,
                        path -> project.resolve(path.relativePath()).toString(),
                        cancelled::get));
    }

    @Test
    void hashesDifferentSizesWithoutCarryingContentAcrossFiles(@TempDir Path temp)
            throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        var contents = List.of("select 'данные';\n".repeat(20_000), "short", "",
                "x".repeat(65_536), "y".repeat(65_537), "last");
        var inputs = new java.util.ArrayList<Path>();
        for (int i = 0; i < contents.size(); i++) {
            inputs.add(write(project.resolve(i + ".sql"), contents.get(i)));
        }
        var current = ProjectIndexFiles.inspect(inputs, project, library, path -> 1);
        var stamps = ProjectIndexFiles.hashAll(current,
                path -> project.resolve(path.relativePath()).toString(), () -> false);

        for (int i = 0; i < contents.size(); i++) {
            Assertions.assertArrayEquals(sha256(contents.get(i)),
                    stamps.get(i).contentSha256(), "File " + i);
        }
    }

    @Test
    void hashAllOfManyFilesReadsOnWorkerThreads(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        Set<String> threads = ConcurrentHashMap.newKeySet();

        var stamps = ProjectIndexFiles.hashAll(files.current(),
                files.rendezvousResolver(threads), () -> false);

        Assertions.assertEquals(files.current().size(), stamps.size());
        for (int i = 0; i < stamps.size(); i++) {
            Assertions.assertEquals(files.current().get(i).path(),
                    stamps.get(i).path(), "File " + i);
            Assertions.assertArrayEquals(sha256(files.content(i)),
                    stamps.get(i).contentSha256(), "File " + i);
        }
        Assertions.assertFalse(threads.contains(Thread.currentThread().getName()),
                threads::toString);
        Assertions.assertEquals(2, ManyInputFiles.digestThreadCount(threads),
                threads::toString);
    }

    @Test
    void hashAllFailsAtTheFirstUnreadableFileInOrder(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        Files.delete(files.file(400));
        Files.delete(files.file(100));

        var failure = Assertions.assertThrows(java.io.IOException.class,
                () -> ProjectIndexFiles.hashAll(files.current(),
                        files.resolver(), () -> false));

        Assertions.assertTrue(failure.getMessage().endsWith("100.sql"),
                failure::getMessage);
        Assertions.assertEquals(List.of(), ManyInputFiles.liveDigestThreads());
    }

    @Test
    void hashAllLeavesNoDigestThreadsAfterCancellation(@TempDir Path temp)
            throws Exception {
        var files = ManyInputFiles.write(temp, 600);
        var checks = new AtomicInteger();

        Assertions.assertThrows(InterruptedException.class,
                () -> ProjectIndexFiles.hashAll(files.current(),
                        files.resolver(), () -> checks.incrementAndGet() > 50));

        Assertions.assertEquals(List.of(), ManyInputFiles.liveDigestThreads());
    }

    @Test
    void digestReaderResetsAfterPartialCancellation(@TempDir Path temp)
            throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        Path large = write(project.resolve("large.sql"), "x".repeat(200_000));
        Path small = write(project.resolve("small.sql"), "next");
        var current = ProjectIndexFiles.inspect(List.of(large, small), project,
                library, path -> 1);
        var checks = new AtomicInteger();
        var reader = ProjectIndexFiles.digestReader(
                path -> project.resolve(path.relativePath()).toString(),
                () -> checks.incrementAndGet() == 3);

        Assertions.assertThrows(InterruptedException.class,
                () -> reader.sha256(current.getFirst()));
        Assertions.assertArrayEquals(sha256("next"), reader.sha256(current.get(1)));
        Assertions.assertArrayEquals(sha256("x".repeat(200_000)),
                reader.sha256(current.getFirst()));
    }

    @Test
    void digestReaderResetsAfterReadFailure(@TempDir Path temp) throws Exception {
        Path project = Files.createDirectories(temp.resolve("project"));
        Path library = Files.createDirectories(temp.resolve("library"));
        Path first = write(project.resolve("first.sql"), "first");
        Path removed = write(project.resolve("removed.sql"), "removed");
        Path empty = write(project.resolve("empty.sql"), "");
        var current = ProjectIndexFiles.inspect(List.of(first, removed, empty),
                project, library, path -> 1);
        var reader = ProjectIndexFiles.digestReader(
                path -> project.resolve(path.relativePath()).toString(), () -> false);
        Files.delete(removed);

        Assertions.assertArrayEquals(sha256("first"), reader.sha256(current.getFirst()));
        Assertions.assertThrows(java.io.IOException.class,
                () -> reader.sha256(current.get(1)));
        Assertions.assertArrayEquals(sha256(""), reader.sha256(current.get(2)));
    }

    private static IndexPathRef ref(String relativePath) {
        return new IndexPathRef(IndexPathOrigin.PROJECT, relativePath);
    }

    private static Path write(Path path, String value) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, value);
        return path;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    private static ProjectInputFingerprint fingerprint(
            Path path, String value) {
        return new ProjectInputFingerprint(path,
                value.getBytes(StandardCharsets.UTF_8).length,
                sha256(value));
    }
}
