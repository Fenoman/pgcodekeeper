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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndex.Attribution;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.Result;
import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndexBuilder.Source;

class GitAuthorIndexTransferTest {

    private static final int NO_LIMIT = GitAuthorIndexStore.MAX_ENTRIES;

    @TempDir
    Path temporary;

    @Test
    void fastForwardTransfersWithOneAddedCommit() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId first = git.commit("Alice", 100, Map.of("a.sql", "a"),
                    Set.of());
            ObjectId second = git.commit("Bob", 200, Map.of("b.sql", "b"),
                    Set.of());

            Result result = transfer(git, first, second);

            assertEquals(Source.RANGE, result.source());
            assertEquals(1, result.commitsAdded());
            assertEquals(0, result.commitsDropped());
            assertEquals(0, result.taintedPaths());
            assertEquals(second.name(), result.index().head());
            assertEquals(Map.of(
                    "a.sql", new Attribution("Alice", 100),
                    "b.sql", new Attribution("Bob", 200)),
                    result.index().entries());
        }
    }

    @Test
    void mergeOfOlderDatedBranchKeepsNewerStoredAuthor() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId stored = divergedEdits(git, 150, 200);
            ObjectId merge = git.merge("Merger", 300, "side");

            Result result = transfer(git, stored, merge);

            assertEquals(Source.RANGE, result.source());
            assertEquals(new Attribution("Alice", 200),
                    result.index().get("a.sql"));
            assertEquals(full(git, merge).entries(), result.index().entries());
        }
    }

    @Test
    void mergeOfNewerBranchTakesBranchAuthor() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId stored = divergedEdits(git, 250, 200);
            ObjectId merge = git.merge("Merger", 300, "side");

            Result result = transfer(git, stored, merge);

            assertEquals(new Attribution("Carol", 250),
                    result.index().get("a.sql"));
            assertEquals(full(git, merge).entries(), result.index().entries());
        }
    }

    @Test
    void resetToAncestorRewalksTaintedPaths() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            ObjectId alice = git.commit("Alice", 100, Map.of("a.sql", "a"),
                    Set.of());
            ObjectId dan = git.commit("Dan", 200,
                    Map.of("a.sql", "a2", "new.sql", "n"), Set.of());
            git.resetHard(alice.name());

            Result result = transfer(git, dan, git.head());

            assertEquals(Source.RANGE, result.source());
            assertEquals(new Attribution("Alice", 100),
                    result.index().get("a.sql"));
            assertNull(result.index().get("new.sql"));
            assertEquals(0, result.commitsAdded());
            assertEquals(1, result.commitsDropped());
            assertEquals(2, result.taintedPaths());
        }
    }

    @Test
    void rebaseMatchesFullBuild() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("base.sql", "base"), Set.of());
            git.branch("upstream", "master");
            ObjectId local = git.commit("Me", 200,
                    Map.of("base.sql", "local edit", "local.sql", "local"),
                    Set.of());
            git.checkout("upstream");
            git.commit("Bob", 300, Map.of("base.sql", "upstream edit",
                    "up.sql", "up"), Set.of());
            git.checkout("master");
            git.resetHard("upstream");
            ObjectId rebased = git.commit("Me", 400,
                    Map.of("base.sql", "local edit", "local.sql", "local"),
                    Set.of());

            Result result = transfer(git, local, rebased);

            assertEquals(Source.RANGE, result.source());
            assertEquals(full(git, rebased).entries(),
                    result.index().entries());
        }
    }

    @Test
    void equalCommitTimePrefersAddedCommit() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Root", 100, Map.of("a.sql", "v0"), Set.of());
            git.branch("side", "master");
            ObjectId stored = git.commit("Alice", 200, Map.of("a.sql", "alice"),
                    Set.of());
            git.checkout("side");
            git.commit("Bob", 200, Map.of("a.sql", "bob"), Set.of());
            git.checkout("master");
            ObjectId merge = git.merge("Merger", 300, "side");

            Result result = transfer(git, stored, merge);

            assertEquals(new Attribution("Bob", 200),
                    result.index().get("a.sql"));
        }
    }

    @Test
    void baseWithFewestAddedAndDroppedCommitsIsChosen() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            List<ObjectId> commits = new ArrayList<>();
            for (int i = 0; i < 11; i++) {
                commits.add(git.commit("Author-" + i, 100 + i,
                        Map.of("file-" + i + ".sql", "v" + i), Set.of()));
            }
            ObjectId head = commits.get(10);

            Result result = builder(git).build(head,
                    List.of(full(git, commits.get(0)), full(git, commits.get(9))),
                    Set.of(), decided -> {
                    }, () -> false);

            assertEquals(Source.RANGE, result.source());
            assertEquals(1, result.commitsAdded());
            assertEquals(full(git, head).entries(), result.index().entries());
        }
    }

    @Test
    void missingBaseHeadIsSkipped() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("a.sql", "a"), Set.of());
            GitAuthorIndex ghost = GitAuthorIndex.of("0123456789".repeat(4),
                    Map.of("ghost.sql", new Attribution("Ghost", 1)));

            Result result = builder(git).build(git.head(), List.of(ghost),
                    Set.of(), decided -> {
                    }, () -> false);

            assertEquals(Source.FULL, result.source());
            assertEquals(full(git, git.head()).entries(),
                    result.index().entries());
        }
    }

    @Test
    void unrelatedHistoryFallsBackToFullBuild() throws Exception {
        try (var git = GitHistoryFixture.init(temporary.resolve("repo"))) {
            git.commit("Alice", 100, Map.of("a.sql", "a"), Set.of());
            git.orphan("orphan");
            ObjectId unrelated = git.commit("Olga", 150, Map.of("o.sql", "o"),
                    Set.of());
            git.checkout("master");
            ObjectId head = git.commit("Bob", 200, Map.of("b.sql", "b"),
                    Set.of());

            Result result = transfer(git, unrelated, head);

            assertEquals(Source.FULL, result.source());
            assertEquals(full(git, head).entries(), result.index().entries());
        }
    }

    @Test
    void transferEqualsFullBuildOnGeneratedHistory() throws Exception {
        Path workTree = temporary.resolve("repo");
        try (var git = GitHistoryFixture.init(workTree)) {
            List<ObjectId> heads = generatedHistory(git, workTree,
                    new Random(20261209));
            Map<ObjectId, GitAuthorIndex> fulls = new HashMap<>();
            for (ObjectId head : heads) {
                fulls.put(head, full(git, head));
            }

            int compared = 0;
            for (ObjectId stored : heads) {
                for (ObjectId target : heads) {
                    if (stored.equals(target)
                            || !haveCommonAncestor(git, stored, target)) {
                        continue;
                    }
                    Result result = builder(git).build(target,
                            List.of(fulls.get(stored)), Set.of(), decided -> {
                            }, () -> false);
                    assertEquals(Source.RANGE, result.source());
                    assertEquals(fulls.get(target).entries(),
                            result.index().entries(),
                            "transfer " + stored.name() + " -> "
                                    + target.name());
                    compared++;
                }
            }
            assertTrue(compared >= 45, "compared " + compared + " pairs");
        }
    }

    /**
     * Writes a root commit, a branch {@code side} where Carol edits
     * {@code a.sql} and a commit on {@code master} where Alice edits it.
     * Returns the head of {@code master}.
     */
    private static ObjectId divergedEdits(GitHistoryFixture git, int carolTime,
            int aliceTime) throws Exception {
        git.commit("Root", 100, Map.of("a.sql", "v0", "keep.sql", "k"),
                Set.of());
        git.branch("side", "master");
        git.checkout("side");
        git.commit("Carol", carolTime, Map.of("a.sql", "carol"), Set.of());
        git.checkout("master");
        return git.commit("Alice", aliceTime, Map.of("a.sql", "alice"),
                Set.of());
    }

    /**
     * Builds a seeded history of 60 steps over three branches and eight
     * files: additions, edits, deletions and merges. Every commit is later
     * than its parents and no two commits share a time. Returns ten distinct
     * heads spread over the history and the branches.
     */
    private static List<ObjectId> generatedHistory(GitHistoryFixture git,
            Path workTree, Random random) throws Exception {
        List<String> files = List.of("a.sql", "b.sql", "c.sql", "d.sql",
                "dir/e.sql", "dir/f.sql", "dir/sub/g.sql", "h.sql");
        List<String> authors = List.of("Alice", "Bob", "Carol", "Dan");
        List<String> branches = List.of("master", "one", "two");
        int clock = 1000;

        git.commit("Root", clock, Map.of("a.sql", "root", "b.sql", "root"),
                Set.of());
        git.branch("one", "master");
        git.branch("two", "master");

        Set<ObjectId> seen = new HashSet<>();
        List<ObjectId> candidates = new ArrayList<>();
        for (int step = 0; step < 60; step++) {
            clock += 10;
            String branch = branches.get(random.nextInt(branches.size()));
            git.checkout(branch);
            String author = authors.get(random.nextInt(authors.size()));
            if (random.nextInt(10) < 3) {
                String other = branches.get(random.nextInt(branches.size()));
                if (!other.equals(branch)) {
                    git.merge(author, clock, other);
                }
            } else {
                Map<String, String> writes = new TreeMap<>();
                Set<String> deletes = new HashSet<>();
                int changes = 1 + random.nextInt(3);
                for (int i = 0; i < changes; i++) {
                    String file = files.get(random.nextInt(files.size()));
                    if (writes.containsKey(file) || deletes.contains(file)) {
                        continue;
                    }
                    boolean exists = Files.exists(workTree.resolve(file));
                    if (exists && random.nextInt(4) == 0) {
                        deletes.add(file);
                    } else {
                        writes.put(file, file + " at " + clock);
                    }
                }
                git.commit(author, clock, writes, deletes);
            }
            ObjectId head = git.head();
            if (step % 5 == 4 && seen.add(head)) {
                candidates.add(head);
            }
        }
        for (String branch : branches) {
            git.checkout(branch);
            if (seen.add(git.head())) {
                candidates.add(git.head());
            }
        }
        return candidates.subList(Math.max(0, candidates.size() - 10),
                candidates.size());
    }

    private static boolean haveCommonAncestor(GitHistoryFixture git,
            ObjectId a, ObjectId b) throws IOException {
        try (RevWalk walk = new RevWalk(git.repository())) {
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(a));
            walk.markStart(walk.parseCommit(b));
            return walk.next() != null;
        }
    }

    private static Result transfer(GitHistoryFixture git, ObjectId stored,
            ObjectId target) throws Exception {
        return builder(git).build(target, List.of(full(git, stored)),
                Set.of(), decided -> {
                }, () -> false);
    }

    private static GitAuthorIndex full(GitHistoryFixture git, ObjectId head)
            throws Exception {
        Result result = builder(git).build(head, List.of(), Set.of(),
                decided -> {
                }, () -> false);
        assertEquals(Source.FULL, result.source());
        return result.index();
    }

    private static GitAuthorIndexBuilder builder(GitHistoryFixture git) {
        return new GitAuthorIndexBuilder(git.repository(), "", NO_LIMIT);
    }
}
