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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffEntry.ChangeType;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.PathFilterGroup;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.eclipse.jgit.util.io.NullOutputStream;

import ru.taximaxim.codekeeper.ui.differ.GitAuthorIndex.Attribution;

/**
 * Builds the Git author index of one HEAD for the paths under a project
 * prefix.
 *
 * <p>Author rule. The history is walked from HEAD without merge commits.
 * Each commit is compared with its first parent, a root commit with the empty
 * tree, without rename detection. A commit touches the new path of every
 * change except a deletion. The first commit of the walk that touches a path,
 * the newest by commit time, gives the path its author and commit time. A
 * path that only merge commits touched has no author.
 *
 * <p>Requested paths. The caller learns the authors of the requested paths
 * as soon as every one of them is decided, before the rest of the history is
 * walked. A requested path that no commit touches is decided when the history
 * ends.
 *
 * <p>Transfer. With a snapshot {@code S} of another HEAD the index of HEAD
 * {@code N} is carried over instead of walking the whole history:
 * <ul>
 * <li>{@code A} are the commits of {@code N} that {@code S} does not have,
 * {@code D} the commits of {@code S} that {@code N} does not have. The paths
 * {@code D} touches are tainted.</li>
 * <li>An untainted path takes the newer of its author in {@code S} and its
 * first touch in {@code A}, and {@code A} wins a tie. The newest commit of
 * the history of {@code S} that touches such a path lies in the history
 * shared with {@code N}.</li>
 * <li>A tainted path is looked up by a walk from {@code N} restricted to the
 * tainted paths.</li>
 * </ul>
 * The snapshot with the fewest commits in {@code A} and {@code D} is the
 * base. A snapshot whose HEAD is missing from the repository is skipped. A
 * base without a common ancestor with {@code N} falls back to a full walk.
 *
 * <p>Limits. An index of more than {@code maxPaths} paths is abandoned, and
 * the walk continues only until the requested paths are decided.
 */
final class GitAuthorIndexBuilder {

    enum Source {
        /** The whole history from HEAD was walked. */
        FULL,
        /** The index was carried over from a snapshot of another HEAD. */
        RANGE
    }

    /**
     * Outcome of a build. The index is null when the build was cancelled or
     * the history touched more than {@code maxPaths} paths.
     */
    record Result(GitAuthorIndex index, Source source, int commitsAdded,
            int commitsDropped, int taintedPaths, int commitsWalked) {
    }

    /**
     * Authors found by a walk restricted to some paths. The walk is complete
     * unless it was cancelled.
     */
    record WalkResult(Map<String, Attribution> found, boolean complete) {
    }

    private record Base(GitAuthorIndex index, ObjectId id, int commitsAdded,
            int commitsDropped) {
    }

    private final Repository repository;
    private final String prefix;
    private final int maxPaths;
    private volatile Result progress =
            new Result(null, Source.FULL, 0, 0, 0, 0);

    GitAuthorIndexBuilder(Repository repository, String prefix, int maxPaths) {
        this.repository = Objects.requireNonNull(repository, "repository"); //$NON-NLS-1$
        this.prefix = Objects.requireNonNull(prefix, "prefix"); //$NON-NLS-1$
        if (maxPaths < 1) {
            throw new IllegalArgumentException(
                    "maxPaths must be positive"); //$NON-NLS-1$
        }
        this.maxPaths = maxPaths;
    }

    /**
     * Builds the index of the given HEAD.
     *
     * @param onRequestedDecided receives, exactly once, the authors of the
     *        requested paths that have one, as soon as every requested path is
     *        decided. It is not called when the build is cancelled first.
     */
    Result build(ObjectId head, List<GitAuthorIndex> bases,
            Set<String> requested,
            Consumer<Map<String, String>> onRequestedDecided,
            BooleanSupplier isCancelled) throws IOException {
        Objects.requireNonNull(head, "head"); //$NON-NLS-1$
        Objects.requireNonNull(bases, "bases"); //$NON-NLS-1$
        var decisions = new RequestedDecisions(requested, onRequestedDecided);
        Objects.requireNonNull(isCancelled, "isCancelled"); //$NON-NLS-1$
        Base base = chooseBase(head, bases, isCancelled);
        if (base == null) {
            return fullBuild(head, decisions, isCancelled);
        }
        return transfer(head, base, decisions, isCancelled);
    }

    /**
     * Returns the source and the counters of the running build as far as
     * they are known, with a null index. Called from the callback of
     * {@link #build}, it describes the build that decided the requested
     * paths.
     */
    Result progress() {
        return progress;
    }

    /**
     * Walks the history from {@code start} for the given paths only and
     * stops as soon as each of them is found or the history ends.
     */
    static WalkResult targetedWalk(Repository repository, ObjectId start,
            Set<String> paths, BooleanSupplier isCancelled) throws IOException {
        Map<String, Attribution> found = new HashMap<>();
        int[] walked = new int[1];
        boolean complete = targetedWalk(repository, start, paths, isCancelled,
                found::put, walked);
        return new WalkResult(Collections.unmodifiableMap(found), complete);
    }

    private static boolean targetedWalk(Repository repository, ObjectId start,
            Set<String> paths, BooleanSupplier isCancelled,
            BiConsumer<String, Attribution> onFound, int[] walked)
            throws IOException {
        if (paths.isEmpty()) {
            return true;
        }
        Set<String> pending = new HashSet<>(paths);
        return walk(repository, start, null,
                PathFilterGroup.createFromStrings(paths), isCancelled,
                (attribution, touched) -> {
                    walked[0]++;
                    for (String path : touched) {
                        if (pending.remove(path)) {
                            onFound.accept(path, attribution);
                        }
                    }
                    return !pending.isEmpty();
                });
    }

    private Result fullBuild(ObjectId head, RequestedDecisions decisions,
            BooleanSupplier isCancelled) throws IOException {
        progress = new Result(null, Source.FULL, 0, 0, 0, 0);
        decisions.announceIfDecided();
        var full = new FullBuild(decisions, maxPaths);
        if (!walk(repository, head, null, prefixFilter(), isCancelled, full)) {
            return new Result(null, Source.FULL, 0, 0, 0, full.walked);
        }
        decisions.announceAtHistoryEnd();
        GitAuthorIndex index = full.overLimit ? null
                : GitAuthorIndex.of(head.name(), full.entries);
        return new Result(index, Source.FULL, 0, 0, 0, full.walked);
    }

    private Result transfer(ObjectId head, Base base,
            RequestedDecisions decisions, BooleanSupplier isCancelled)
            throws IOException {
        progress = rangeResult(null, base, Set.of(), new int[1]);
        decisions.announceIfDecided();
        Map<String, Attribution> added = new HashMap<>();
        Set<String> tainted = new HashSet<>();
        int[] walked = new int[1];
        boolean complete = walk(repository, head, base.id(), prefixFilter(),
                isCancelled, (attribution, touched) -> {
                    walked[0]++;
                    touched.forEach(path -> added.putIfAbsent(path, attribution));
                    return true;
                }) && walk(repository, base.id(), head, prefixFilter(),
                        isCancelled, (attribution, touched) -> {
                            walked[0]++;
                            tainted.addAll(touched);
                            return true;
                        });
        if (!complete) {
            return rangeResult(null, base, tainted, walked);
        }
        progress = rangeResult(null, base, tainted, walked);

        Map<String, Attribution> entries = new HashMap<>();
        base.index().entries().forEach((path, stored) -> {
            if (!tainted.contains(path)) {
                entries.put(path, stored);
            }
        });
        added.forEach((path, attribution) -> {
            if (!tainted.contains(path)) {
                entries.merge(path, attribution, (stored, fresh) ->
                        fresh.commitTime() >= stored.commitTime()
                                ? fresh : stored);
            }
        });
        for (String path : decisions.pending()) {
            if (!tainted.contains(path)) {
                decisions.decide(path, entries.get(path));
            }
        }
        decisions.announceIfDecided();

        complete = targetedWalk(repository, head, tainted, isCancelled,
                (path, attribution) -> {
                    entries.put(path, attribution);
                    decisions.decide(path, attribution);
                    decisions.announceIfDecided();
                }, walked);
        if (!complete) {
            return rangeResult(null, base, tainted, walked);
        }
        decisions.announceAtHistoryEnd();
        GitAuthorIndex index = entries.size() > maxPaths ? null
                : GitAuthorIndex.of(head.name(), entries);
        return rangeResult(index, base, tainted, walked);
    }

    private static Result rangeResult(GitAuthorIndex index, Base base,
            Set<String> tainted, int[] walked) {
        return new Result(index, Source.RANGE, base.commitsAdded(),
                base.commitsDropped(), tainted.size(), walked[0]);
    }

    /**
     * Picks the snapshot with the fewest commits in {@code A} and {@code D},
     * counted on commit headers only. Returns null when no snapshot has its
     * HEAD in the repository and a common ancestor with {@code head}.
     */
    private Base chooseBase(ObjectId head, List<GitAuthorIndex> bases,
            BooleanSupplier isCancelled) throws IOException {
        Base best = null;
        for (GitAuthorIndex candidate : bases) {
            ObjectId id;
            try {
                id = ObjectId.fromString(candidate.head());
            } catch (IllegalArgumentException ex) {
                continue;
            }
            try {
                if (!haveCommonAncestor(head, id)) {
                    continue;
                }
                int commitsAdded = countCommits(head, id, isCancelled);
                int commitsDropped = countCommits(id, head, isCancelled);
                if (best == null || commitsAdded + commitsDropped
                        < best.commitsAdded() + best.commitsDropped()) {
                    best = new Base(candidate, id, commitsAdded,
                            commitsDropped);
                }
            } catch (MissingObjectException | IncorrectObjectTypeException ex) {
                // The snapshot HEAD is gone from the repository.
            }
        }
        return best;
    }

    private boolean haveCommonAncestor(ObjectId first, ObjectId second)
            throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(first));
            walk.markStart(walk.parseCommit(second));
            return walk.next() != null;
        }
    }

    private int countCommits(ObjectId start, ObjectId uninteresting,
            BooleanSupplier isCancelled) throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            walk.setRetainBody(false);
            walk.setRevFilter(RevFilter.NO_MERGES);
            walk.markStart(walk.parseCommit(start));
            walk.markUninteresting(walk.parseCommit(uninteresting));
            int count = 0;
            for (RevCommit commit = walk.next(); commit != null
                    && !isCancelled.getAsBoolean(); commit = walk.next()) {
                count++;
            }
            return count;
        }
    }

    private TreeFilter prefixFilter() {
        return prefix.isEmpty() ? TreeFilter.ALL : PathFilter.create(prefix);
    }

    /**
     * Walks the non-merge history from {@code start}, without the history of
     * {@code uninteresting} when it is not null, and reports the paths each
     * commit touches within the filter.
     *
     * @return false if the walk was cancelled
     */
    private static boolean walk(Repository repository, ObjectId start,
            ObjectId uninteresting, TreeFilter filter,
            BooleanSupplier isCancelled, CommitVisitor visitor)
            throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            return walk(walk, repository, start, uninteresting, filter,
                    isCancelled, visitor);
        }
    }

    /**
     * Walks the history like {@link #walk(Repository, ObjectId, ObjectId,
     * TreeFilter, BooleanSupplier, CommitVisitor)} on a walk the caller owns.
     */
    static boolean walk(RevWalk walk, Repository repository, ObjectId start,
            ObjectId uninteresting, TreeFilter filter,
            BooleanSupplier isCancelled, CommitVisitor visitor)
            throws IOException {
        try (DiffFormatter diff =
                new DiffFormatter(NullOutputStream.INSTANCE)) {
            walk.setRevFilter(NO_MERGES_DROPPING_BODIES);
            walk.markStart(walk.parseCommit(start));
            if (uninteresting != null) {
                walk.markUninteresting(walk.parseCommit(uninteresting));
            }
            diff.setRepository(repository);
            diff.setDetectRenames(false);
            diff.setPathFilter(filter);
            List<String> touched = new ArrayList<>();
            for (RevCommit commit : walk) {
                if (isCancelled.getAsBoolean()) {
                    return false;
                }
                RevTree parent = null;
                if (commit.getParentCount() > 0) {
                    RevCommit first = commit.getParent(0);
                    walk.parseHeaders(first);
                    parent = first.getTree();
                }
                touched.clear();
                for (DiffEntry entry : diff.scan(parent, commit.getTree())) {
                    if (entry.getChangeType() != ChangeType.DELETE) {
                        touched.add(entry.getNewPath());
                    }
                }
                var attribution = new Attribution(
                        commit.getAuthorIdent().getName(),
                        commit.getCommitTime());
                commit.disposeBody();
                if (!visitor.visit(attribution, touched)) {
                    return true;
                }
            }
            return true;
        }
    }

    /**
     * Skips merges like {@link RevFilter#NO_MERGES} and drops the raw body of
     * each merge it skips. A walk keeps the body of every commit whose headers
     * it parsed until the walk ends, and nothing reads a skipped merge again.
     */
    private static final RevFilter NO_MERGES_DROPPING_BODIES = new RevFilter() {

        @Override
        public boolean include(RevWalk walker, RevCommit commit) {
            if (commit.getParentCount() < 2) {
                return true;
            }
            commit.disposeBody();
            return false;
        }

        @Override
        public boolean requiresCommitBody() {
            return false;
        }

        @Override
        public RevFilter clone() {
            return this;
        }

        @Override
        public String toString() {
            return "NO_MERGES_DROPPING_BODIES"; //$NON-NLS-1$
        }
    };

    @FunctionalInterface
    interface CommitVisitor {

        /**
         * Receives one commit of the walk and the paths it touches.
         *
         * @return false to stop the walk
         */
        boolean visit(Attribution attribution, List<String> touched);
    }

    private static final class FullBuild implements CommitVisitor {

        private final RequestedDecisions decisions;
        private final int maxPaths;
        private final Map<String, Attribution> entries = new HashMap<>();
        private boolean overLimit;
        private int walked;

        private FullBuild(RequestedDecisions decisions, int maxPaths) {
            this.decisions = decisions;
            this.maxPaths = maxPaths;
        }

        @Override
        public boolean visit(Attribution attribution, List<String> touched) {
            walked++;
            for (String path : touched) {
                decisions.see(path, attribution);
                if (!overLimit && entries.putIfAbsent(path, attribution) == null
                        && entries.size() > maxPaths) {
                    overLimit = true;
                    entries.clear();
                }
            }
            decisions.announceIfDecided();
            return !overLimit || !decisions.announced();
        }
    }

    /**
     * Tracks the requested paths and announces their authors once.
     */
    private static final class RequestedDecisions {

        private final Set<String> pending;
        private final Map<String, String> authors = new LinkedHashMap<>();
        private final Consumer<Map<String, String>> listener;
        private boolean announced;

        private RequestedDecisions(Set<String> requested,
                Consumer<Map<String, String>> listener) {
            this.pending = new HashSet<>(
                    Objects.requireNonNull(requested, "requested")); //$NON-NLS-1$
            this.listener = Objects.requireNonNull(listener,
                    "onRequestedDecided"); //$NON-NLS-1$
        }

        void see(String path, Attribution attribution) {
            if (pending.remove(path)) {
                authors.put(path, attribution.author());
            }
        }

        /**
         * Decides a pending path, with no author when the attribution is
         * null.
         */
        void decide(String path, Attribution attribution) {
            if (attribution != null) {
                see(path, attribution);
            } else {
                pending.remove(path);
            }
        }

        List<String> pending() {
            return new ArrayList<>(pending);
        }

        void announceIfDecided() {
            if (!announced && pending.isEmpty()) {
                announce();
            }
        }

        /**
         * Announces the requested paths at the end of the history, where the
         * paths still pending have no author.
         */
        void announceAtHistoryEnd() {
            if (!announced) {
                announce();
            }
        }

        boolean announced() {
            return announced;
        }

        private void announce() {
            announced = true;
            listener.accept(Collections.unmodifiableMap(authors));
        }
    }
}
