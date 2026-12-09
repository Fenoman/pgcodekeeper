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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndex.Attribution;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.Result;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.Source;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.WalkResult;

class GitAuthorIndexBuilderTest {

    private static final int NO_LIMIT = GitAuthorIndexStore.MAX_ENTRIES;

    @TempDir
    Path temporary;

    @Test
    void fullBuildKeepsNewestNonMergeCommitPerPath() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("a.sql", "a1", "b.sql", "b1"),
                    Set.of());
            git.commit("Bob", 200, Map.of("b.sql", "b2"), Set.of());
            git.commit("Carol", 300, Map.of(), Set.of("a.sql"));

            Result result = build(git, "", NO_LIMIT, Set.of(), decided -> {
            }, () -> false);

            assertEquals(Source.FULL, result.source());
            assertEquals(git.head().name(), result.index().head());
            assertEquals(Map.of(
                    "a.sql", new Attribution("Alice", 100),
                    "b.sql", new Attribution("Bob", 200)),
                    result.index().entries());
        }
    }

    @Test
    void pathAddedOnlyByMergeHasNoAuthor() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("base.sql", "base"), Set.of());
            git.branch("side", "master");
            git.checkout("side");
            git.commit("Dan", 200, Map.of("side.sql", "side"), Set.of());
            git.checkout("master");
            git.mergeAdding("Eve", 300, "side",
                    Map.of("merge-only.sql", "merge"));

            GitAuthorIndex index = build(git, "", NO_LIMIT, Set.of(),
                    decided -> {
                    }, () -> false).index();

            assertNull(index.get("merge-only.sql"));
            assertEquals(new Attribution("Dan", 200), index.get("side.sql"));
            assertEquals(new Attribution("Alice", 100), index.get("base.sql"));
        }
    }

    /**
     * A finished walk holds no raw commit body. A full build of OmniX_DB
     * walks about 33 600 commits, and their bodies would otherwise stay on
     * the heap, merges included, until the walk ends.
     */
    @Test
    void walkReleasesCommitBodies() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId alice = git.commit("Alice", 100,
                    Map.of("base.sql", "base"), Set.of());
            git.branch("side", "master");
            git.checkout("side");
            ObjectId dan = git.commit("Dan", 200,
                    Map.of("side.sql", "side"), Set.of());
            git.checkout("master");
            ObjectId bob = git.commit("Bob", 250,
                    Map.of("main.sql", "main"), Set.of());
            ObjectId eve = git.merge("Eve", 300, "side");

            var authors = new HashSet<String>();
            try (RevWalk walk = new RevWalk(git.repository())) {
                assertTrue(GitAuthorIndexBuilder.walk(walk, git.repository(),
                        git.head(), null, TreeFilter.ALL, () -> false,
                        (attribution, touched) -> authors.add(
                                attribution.author()) || true));

                assertEquals(Set.of("Alice", "Bob", "Dan"), authors);
                for (var commit : Map.of("Alice", alice, "Dan", dan,
                        "Bob", bob, "Eve", eve).entrySet()) {
                    assertNull(walk.lookupCommit(commit.getValue())
                            .getRawBuffer(), commit.getKey()
                            + " must not keep its commit body");
                }
            }
        }
    }

    @Test
    void requestedAuthorsAreDecidedBeforeHistoryEnds() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            thirtyCommits(git);
            AtomicInteger checks = new AtomicInteger();
            List<Map<String, String>> decisions = new ArrayList<>();
            List<Integer> checksAtDecision = new ArrayList<>();

            Result result = build(git, "", NO_LIMIT, Set.of("new.sql"),
                    decided -> {
                        decisions.add(decided);
                        checksAtDecision.add(checks.get());
                    }, () -> {
                        checks.incrementAndGet();
                        return false;
                    });

            assertEquals(List.of(Map.of("new.sql", "Zed")), decisions);
            assertEquals(30, result.commitsWalked());
            assertTrue(checksAtDecision.get(0) < result.commitsWalked(),
                    "decided after " + checksAtDecision.get(0) + " checks");
        }
    }

    @Test
    void requestedPathAbsentFromHistoryIsDecidedAtTheEnd() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            thirtyCommits(git);
            AtomicInteger checks = new AtomicInteger();
            List<Map<String, String>> decisions = new ArrayList<>();
            List<Integer> checksAtDecision = new ArrayList<>();

            Result result = build(git, "", NO_LIMIT, Set.of("missing.sql"),
                    decided -> {
                        decisions.add(decided);
                        checksAtDecision.add(checks.get());
                    }, () -> {
                        checks.incrementAndGet();
                        return false;
                    });

            assertEquals(List.of(Map.of()), decisions);
            assertTrue(checksAtDecision.get(0) >= result.commitsWalked());
        }
    }

    @Test
    void cancelledBuildReturnsNoIndex() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            thirtyCommits(git);
            AtomicInteger checks = new AtomicInteger();
            List<Map<String, String>> decisions = new ArrayList<>();

            Result result = build(git, "", NO_LIMIT, Set.of("missing.sql"),
                    decisions::add, () -> checks.incrementAndGet() > 1);

            assertNull(result.index());
            assertTrue(decisions.isEmpty());
        }
    }

    @Test
    void pathLimitAbandonsIndexAndStillAnswersRequested() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("a.sql", "a"), Set.of());
            git.commit("Bob", 200, Map.of("b.sql", "b"), Set.of());
            git.commit("Carol", 300, Map.of("c.sql", "c"), Set.of());
            List<Map<String, String>> decisions = new ArrayList<>();

            Result result = build(git, "", 2, Set.of("a.sql"),
                    decisions::add, () -> false);

            assertNull(result.index());
            assertEquals(List.of(Map.of("a.sql", "Alice")), decisions);
        }
    }

    @Test
    void prefixLimitsIndexToProjectDirectory() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("db/x.sql", "x", "docs/y.md", "y"),
                    Set.of());

            GitAuthorIndex index = build(git, "db", NO_LIMIT, Set.of(),
                    decided -> {
                    }, () -> false).index();

            assertEquals(Map.of("db/x.sql", new Attribution("Alice", 100)),
                    index.entries());
        }
    }

    @Test
    void cyrillicAndSpacePathsAreIndexed() throws Exception {
        String path = "Scripts/Логическая репликация/Стенд двух.sh";
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Борис", 100, Map.of(path, "echo"), Set.of());

            GitAuthorIndex index = build(git, "", NO_LIMIT, Set.of(),
                    decided -> {
                    }, () -> false).index();

            assertEquals(new Attribution("Борис", 100), index.get(path));
        }
    }

    @Test
    void shallowCloneBuildsWithinAvailableHistory() throws Exception {
        Path origin = temporary.resolve("origin");
        try (var git = GitHistoryFixture.init(origin)) {
            for (int i = 0; i < 5; i++) {
                git.commit("Author-" + i, 100 + i,
                        Map.of("file-" + i + ".sql", "v" + i), Set.of());
            }
        }

        try (Git clone = Git.cloneRepository()
                .setURI(origin.toUri().toString())
                .setDirectory(temporary.resolve("clone").toFile())
                .setDepth(2)
                .call()) {
            var builder = new GitAuthorIndexBuilder(clone.getRepository(), "",
                    NO_LIMIT);
            GitAuthorIndex index = builder.build(
                    clone.getRepository().resolve(Constants.HEAD), List.of(),
                    Set.of(), decided -> {
                    }, () -> false).index();

            assertEquals(new Attribution("Author-4", 104),
                    index.get("file-4.sql"));
            assertEquals(new Attribution("Author-3", 103),
                    index.get("file-3.sql"));
        }
    }

    @Test
    void targetedWalkStopsWhenAllPathsAreFound() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            thirtyCommits(git);
            AtomicInteger checks = new AtomicInteger();

            WalkResult result = GitAuthorIndexBuilder.targetedWalk(
                    git.repository(), git.head(), Set.of("new.sql"), () -> {
                        checks.incrementAndGet();
                        return false;
                    });

            assertTrue(result.complete());
            assertEquals(Map.of("new.sql", new Attribution("Zed", 129)),
                    result.found());
            assertTrue(checks.get() < 30, "walked " + checks.get());
        }
    }

    private static Result build(GitHistoryFixture git, String prefix,
            int maxPaths, Set<String> requested,
            Consumer<Map<String, String>> onRequestedDecided,
            BooleanSupplier isCancelled) throws Exception {
        return new GitAuthorIndexBuilder(git.repository(), prefix, maxPaths)
                .build(git.head(), List.of(), requested, onRequestedDecided,
                        isCancelled);
    }

    /**
     * Writes 29 commits of numbered files and a last commit by Zed at time
     * 129 that adds {@code new.sql}.
     */
    private static void thirtyCommits(GitHistoryFixture git) throws Exception {
        for (int i = 0; i < 29; i++) {
            git.commit("Author-" + i, 100 + i,
                    Map.of("file-" + i + ".sql", "v" + i), Set.of());
        }
        git.commit("Zed", 129, Map.of("new.sql", "new"), Set.of());
    }
}
