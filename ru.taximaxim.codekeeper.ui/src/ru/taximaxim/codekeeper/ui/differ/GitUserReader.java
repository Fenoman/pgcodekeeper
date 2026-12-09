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
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import org.eclipse.jgit.errors.NoWorkTreeException;
import org.eclipse.jgit.lib.BaseRepositoryBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.IndexDiff;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.filter.PathFilterGroup;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import ru.taximaxim.codekeeper.ui.Log;
import ru.taximaxim.codekeeper.ui.localizations.Messages;

final class GitUserReader implements AutoCloseable {

    public static boolean checkRepo(Path path) {
        FileRepositoryBuilder builder = new FileRepositoryBuilder().findGitDir(path.toFile());
        return builder.getGitDir() != null || builder.getWorkTree() != null;
    }

    private final Repository repo;
    private final Path projectPath;

    /**
     * Base constructor that search git repository from given path
     *
     * @param path project path
     * @throws IOException the repository could not be accessed to configure the rest of the builder's parameters
     * @throws IllegalArgumentException if repository not found
     * @see BaseRepositoryBuilder#requireGitDirOrWorkTree
     */
    public GitUserReader(Path path) throws IOException {
        FileRepositoryBuilder builder = new FileRepositoryBuilder().findGitDir(path.toFile());
        repo = builder.build();
        projectPath = path;
    }

    public Path getLocation() {
        return repo.isBare()
                ? repo.getDirectory().getParentFile().toPath()
                : repo.getWorkTree().toPath();
    }

    Path getGitDirectory() throws IOException {
        return repo.getDirectory().toPath().toRealPath();
    }

    /**
     * Returns the project path relative to the work tree, with {@code /} as
     * the separator. It is empty for a project at the root of the work tree
     * and for a bare repository. Symbolic links on either side are resolved
     * first.
     */
    String projectPrefix() {
        if (repo.isBare()) {
            return ""; //$NON-NLS-1$
        }
        Path workTree = realOrAbsolute(repo.getWorkTree().toPath());
        Path project = realOrAbsolute(projectPath);
        if (!project.startsWith(workTree) || project.equals(workTree)) {
            return ""; //$NON-NLS-1$
        }
        return StreamSupport.stream(workTree.relativize(project).spliterator(),
                false).map(Path::toString)
                .collect(Collectors.joining("/")); //$NON-NLS-1$
    }

    private static Path realOrAbsolute(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ex) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * Looks for the author of the latest changes from the history of git.
     * The values ​​found will be removed from the map
     *
     * @param metas map with elements meta information grouped by their location
     */
    public void parseLastChange(Map<String, List<ElementMetaInfo>> metas) {
        parseLastChange(metas, () -> false);
    }

    public void parseLastChange(Map<String, List<ElementMetaInfo>> metas,
            BooleanSupplier isCancelled) {
        parseLastChange(metas, null, isCancelled);
    }

    /**
     * Looks up the committed authors of the requested paths and removes the
     * paths that get one from the map. With a service the authors come from
     * the author index. Without one the history is walked for the requested
     * paths only and nothing is stored.
     */
    HistoryStats parseLastChange(Map<String, List<ElementMetaInfo>> metas,
            GitAuthorIndexService service, BooleanSupplier isCancelled) {
        int requested = metas.size();
        if (isCancelled.getAsBoolean() || metas.isEmpty()) {
            return HistoryStats.empty(requested, isCancelled.getAsBoolean());
        }

        ObjectId head;
        try {
            head = repo.resolve(Constants.HEAD);
        } catch (IOException ex) {
            Log.log(Log.LOG_ERROR,
                    Messages.DiffTableViewer_error_reading_git_history, ex);
            return HistoryStats.empty(requested, false);
        }
        if (head == null || isCancelled.getAsBoolean()) {
            return HistoryStats.empty(requested, isCancelled.getAsBoolean());
        }

        long started = System.nanoTime();
        if (service != null) {
            try {
                GitAuthorIndexService.Answer answer = service.authors(
                        getGitDirectory(), projectPrefix(), head,
                        Set.copyOf(metas.keySet()), isCancelled);
                int resolved = apply(metas, answer.authors(), isCancelled);
                return new HistoryStats(requested, resolved, answer.source(),
                        answer.fromMemory(), answer.commitsAdded(),
                        answer.commitsDropped(), answer.taintedPaths(),
                        System.nanoTime() - started,
                        answer.cancelled() || isCancelled.getAsBoolean());
            } catch (IOException ex) {
                Log.log(Log.LOG_ERROR,
                        Messages.DiffTableViewer_error_reading_git_history, ex);
                return HistoryStats.empty(requested, false);
            }
        }

        Map<String, String> authors = new LinkedHashMap<>();
        try {
            GitAuthorIndexBuilder.WalkResult walk =
                    GitAuthorIndexBuilder.targetedWalk(repo, head,
                            metas.keySet(), isCancelled);
            walk.found().forEach((path, attribution) ->
                    authors.put(path, attribution.author()));
        } catch (IOException ex) {
            Log.log(Log.LOG_ERROR,
                    Messages.DiffTableViewer_error_reading_git_history, ex);
        }
        int resolved = apply(metas, authors, isCancelled);
        return new HistoryStats(requested, resolved,
                GitAuthorIndexService.Source.NONE, false, 0, 0, 0,
                System.nanoTime() - started, isCancelled.getAsBoolean());
    }

    private static int apply(Map<String, List<ElementMetaInfo>> metas,
            Map<String, String> authors, BooleanSupplier isCancelled) {
        int resolved = 0;
        for (Map.Entry<String, String> author : authors.entrySet()) {
            if (isCancelled.getAsBoolean()) {
                break;
            }
            List<ElementMetaInfo> meta = metas.remove(author.getKey());
            if (meta != null) {
                meta.forEach(e -> e.setGitUser(author.getValue()));
                resolved++;
            }
        }
        return resolved;
    }

    public void parseLocalChanges(Map<String, List<ElementMetaInfo>> metas) {
        parseLocalChanges(metas, () -> false);
    }

    public void parseLocalChanges(Map<String, List<ElementMetaInfo>> metas, BooleanSupplier isCancelled) {
        if (isCancelled.getAsBoolean() || repo.isBare() || metas.isEmpty()) {
            return;
        }
        try {
            ObjectId head = repo.resolve(Constants.HEAD);
            IndexDiff status = new IndexDiff(repo, head, new FileTreeIterator(repo));
            status.setFilter(requestedPathFilter(metas));
            status.diff(new CancellationProgressMonitor(isCancelled), 0, 0,
                    Messages.DiffTableViewer_reading_git_history);
            if (setChanged(status.getAdded(), metas, isCancelled)
                    && setChanged(status.getChanged(), metas, isCancelled)
                    && setChanged(status.getModified(), metas, isCancelled)
                    && setChanged(status.getUntracked(), metas, isCancelled)) {
                // These paths have no committed author at the current HEAD.
                for (String path : status.getAdded()) {
                    if (isCancelled.getAsBoolean()) {
                        return;
                    }
                    metas.remove(path);
                }
                for (String path : status.getUntracked()) {
                    if (isCancelled.getAsBoolean()) {
                        return;
                    }
                    metas.remove(path);
                }
            }
        } catch (IOException | NoWorkTreeException e) {
            Log.log(Log.LOG_ERROR, Messages.GitUserReader_error_reading_local_changes, e);
        }
    }

    static TreeFilter requestedPathFilter(
            Map<String, List<ElementMetaInfo>> metas) {
        return PathFilterGroup.createFromStrings(metas.keySet());
    }

    private static boolean setChanged(Iterable<String> paths, Map<String, List<ElementMetaInfo>> metas,
            BooleanSupplier isCancelled) {
        for (String path : paths) {
            if (isCancelled.getAsBoolean()) {
                return false;
            }
            List<ElementMetaInfo> meta = metas.get(path);
            if (meta != null) {
                meta.forEach(ElementMetaInfo::setChanged);
            }
        }
        return true;
    }

    record HistoryStats(
            int requested,
            int resolved,
            GitAuthorIndexService.Source source,
            boolean fromMemory,
            int commitsAdded,
            int commitsDropped,
            int taintedPaths,
            long historyNanos,
            boolean cancelled) {

        private static HistoryStats empty(int requested,
                boolean cancelled) {
            return new HistoryStats(requested, 0,
                    GitAuthorIndexService.Source.NONE, false, 0, 0, 0, 0,
                    cancelled);
        }
    }

    private static final class CancellationProgressMonitor implements ProgressMonitor {

        private final BooleanSupplier isCancelled;

        private CancellationProgressMonitor(BooleanSupplier isCancelled) {
            this.isCancelled = isCancelled;
        }

        @Override
        public void start(int totalTasks) {
            // no progress reporting is needed here
        }

        @Override
        public void beginTask(String title, int totalWork) {
            // no progress reporting is needed here
        }

        @Override
        public void update(int completed) {
            // no progress reporting is needed here
        }

        @Override
        public void endTask() {
            // no progress reporting is needed here
        }

        @Override
        public boolean isCancelled() {
            return isCancelled.getAsBoolean();
        }

        @Override
        public void showDuration(boolean enabled) {
            // no progress reporting is needed here
        }
    }

    @Override
    public void close() {
        if (repo != null) {
            repo.close();
        }
    }
}
