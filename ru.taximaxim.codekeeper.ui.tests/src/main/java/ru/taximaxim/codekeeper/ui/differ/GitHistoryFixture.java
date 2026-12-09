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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand.FastForwardMode;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.MergeResult.MergeStatus;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;

/**
 * Builds Git histories with chosen authors and commit times for tests of the
 * author index. Author and committer share one identity and one time in
 * seconds, UTC.
 */
final class GitHistoryFixture implements AutoCloseable {

    private final Git git;
    private final Path workTree;

    private GitHistoryFixture(Git git, Path workTree) {
        this.git = git;
        this.workTree = workTree;
    }

    static GitHistoryFixture init(Path dir) throws GitAPIException {
        Git git = Git.init().setDirectory(dir.toFile())
                .setInitialBranch("master").call();
        return new GitHistoryFixture(git, dir);
    }

    RevCommit commit(String author, int time, Map<String, String> writes,
            Set<String> deletes) throws IOException, GitAPIException {
        stage(writes);
        for (String path : deletes) {
            git.rm().addFilepattern(path).call();
        }
        return commitAs(author, time);
    }

    void branch(String name, String startPoint) throws GitAPIException {
        git.branchCreate().setName(name).setStartPoint(startPoint).call();
    }

    void checkout(String nameOrId) throws GitAPIException {
        git.checkout().setName(nameOrId).call();
    }

    /**
     * Merges another branch into the current one with a merge commit that
     * changes nothing beyond the merge itself.
     */
    RevCommit merge(String author, int time, String other)
            throws IOException, GitAPIException {
        return mergeAdding(author, time, other, Map.of());
    }

    /**
     * Merges another branch into the current one with a merge commit that
     * also writes the given files. A conflicting path is resolved by writing
     * {@code "resolved at <time>"} into it.
     */
    RevCommit mergeAdding(String author, int time, String other,
            Map<String, String> writes) throws IOException, GitAPIException {
        MergeResult result = git.merge()
                .include(repository().resolve(other))
                .setFastForward(FastForwardMode.NO_FF)
                .setCommit(false)
                .call();
        if (result.getMergeStatus() == MergeStatus.CONFLICTING) {
            Map<String, String> resolutions = new TreeMap<>();
            DirCache index = repository().readDirCache();
            for (int i = 0; i < index.getEntryCount(); i++) {
                DirCacheEntry entry = index.getEntry(i);
                if (entry.getStage() != DirCacheEntry.STAGE_0) {
                    resolutions.put(entry.getPathString(),
                            "resolved at " + time); //$NON-NLS-1$
                }
            }
            stage(resolutions);
        } else if (!result.getMergeStatus().isSuccessful()) {
            throw new IllegalStateException("Merge failed: " + result); //$NON-NLS-1$
        }
        stage(writes);
        return commitAs(author, time);
    }

    /**
     * Switches to a new branch without history. The next commit is a root
     * commit that keeps the files of the current index.
     */
    void orphan(String name) throws GitAPIException {
        git.checkout().setOrphan(true).setName(name).call();
    }

    void resetHard(String rev) throws GitAPIException {
        git.reset().setMode(ResetType.HARD).setRef(rev).call();
    }

    ObjectId head() throws IOException {
        return repository().resolve(Constants.HEAD);
    }

    Repository repository() {
        return git.getRepository();
    }

    @Override
    public void close() {
        git.close();
    }

    private void stage(Map<String, String> writes)
            throws IOException, GitAPIException {
        for (Map.Entry<String, String> write : writes.entrySet()) {
            Path file = workTree.resolve(write.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, write.getValue());
            git.add().addFilepattern(write.getKey()).call();
        }
    }

    private RevCommit commitAs(String author, int time) throws GitAPIException {
        var ident = new PersonIdent(author, "author@example.com", //$NON-NLS-1$
                Instant.ofEpochSecond(time), ZoneOffset.UTC);
        return git.commit()
                .setMessage(author + " at " + time) //$NON-NLS-1$
                .setAuthor(ident)
                .setCommitter(ident)
                .setAllowEmpty(true)
                .setSign(false)
                .call();
    }
}
