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

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * Last committed author of every path that the history of one HEAD touched.
 *
 * <p>A path missing from the index has no committed author at that HEAD. The
 * index is immutable. Paths are kept in one sorted array and authors in a
 * shared table, so a lookup is a binary search and an index over the 32 000
 * paths of a large project stays within a few MiB of heap.
 */
final class GitAuthorIndex {

    /**
     * Author of the newest non-merge commit that touched a path, with the
     * commit time in seconds since the epoch.
     */
    record Attribution(String author, int commitTime) {
    }

    private final String head;
    private final String[] paths;
    private final String[] authors;
    private final int[] authorIndexes;
    private final int[] commitTimes;

    private GitAuthorIndex(String head, String[] paths, String[] authors,
            int[] authorIndexes, int[] commitTimes) {
        this.head = head;
        this.paths = paths;
        this.authors = authors;
        this.authorIndexes = authorIndexes;
        this.commitTimes = commitTimes;
    }

    /**
     * Copies the entries into a new index.
     *
     * @throws IllegalArgumentException if the head, a path or an author is
     *         empty
     * @throws NullPointerException if the head, a path, an attribution or an
     *         author is null
     */
    static GitAuthorIndex of(String head, Map<String, Attribution> entries) {
        requireText(head, "head"); //$NON-NLS-1$
        Objects.requireNonNull(entries, "entries"); //$NON-NLS-1$
        String[] paths = new String[entries.size()];
        int count = 0;
        for (Map.Entry<String, Attribution> entry : entries.entrySet()) {
            requireText(entry.getKey(), "path"); //$NON-NLS-1$
            Attribution attribution = Objects.requireNonNull(entry.getValue(),
                    "attribution"); //$NON-NLS-1$
            requireText(attribution.author(), "author"); //$NON-NLS-1$
            paths[count++] = entry.getKey();
        }
        Arrays.sort(paths);

        Map<String, Integer> authorSlots = new HashMap<>();
        int[] authorIndexes = new int[paths.length];
        int[] commitTimes = new int[paths.length];
        for (int i = 0; i < paths.length; i++) {
            Attribution attribution = entries.get(paths[i]);
            authorIndexes[i] = authorSlots.computeIfAbsent(
                    attribution.author(), author -> authorSlots.size());
            commitTimes[i] = attribution.commitTime();
        }
        String[] authors = new String[authorSlots.size()];
        authorSlots.forEach((author, slot) -> authors[slot] = author);
        return new GitAuthorIndex(head, paths, authors, authorIndexes,
                commitTimes);
    }

    /**
     * Wraps arrays that already satisfy the invariants of an index: paths are
     * non-empty and strictly ascending, authors are non-empty and every author
     * index points into the author table. The arrays are not copied.
     */
    static GitAuthorIndex ofValidated(String head, String[] paths,
            String[] authors, int[] authorIndexes, int[] commitTimes) {
        return new GitAuthorIndex(head, paths, authors, authorIndexes,
                commitTimes);
    }

    String head() {
        return head;
    }

    /**
     * Returns the attribution of the path, or null when no commit of the
     * history touched it.
     */
    Attribution get(String path) {
        int slot = slot(path);
        return slot < 0 ? null : attribution(slot);
    }

    int size() {
        return paths.length;
    }

    /**
     * Returns an unmodifiable view of the entries in ascending path order.
     */
    Map<String, Attribution> entries() {
        return new EntriesView();
    }

    String path(int slot) {
        return paths[slot];
    }

    String author(int slot) {
        return authors[authorIndexes[slot]];
    }

    int commitTime(int slot) {
        return commitTimes[slot];
    }

    private Attribution attribution(int slot) {
        return new Attribution(author(slot), commitTimes[slot]);
    }

    private int slot(Object path) {
        if (!(path instanceof String text)) {
            return -1;
        }
        int slot = Arrays.binarySearch(paths, text);
        return slot < 0 ? -1 : slot;
    }

    private static void requireText(String value, String name) {
        if (Objects.requireNonNull(value, name).isEmpty()) {
            throw new IllegalArgumentException(name + " is empty"); //$NON-NLS-1$
        }
    }

    private final class EntriesView extends AbstractMap<String, Attribution> {

        @Override
        public Attribution get(Object key) {
            int slot = slot(key);
            return slot < 0 ? null : attribution(slot);
        }

        @Override
        public boolean containsKey(Object key) {
            return slot(key) >= 0;
        }

        @Override
        public int size() {
            return paths.length;
        }

        @Override
        public Set<Map.Entry<String, Attribution>> entrySet() {
            return new AbstractSet<>() {

                @Override
                public Iterator<Map.Entry<String, Attribution>> iterator() {
                    return new Iterator<>() {

                        private int next;

                        @Override
                        public boolean hasNext() {
                            return next < paths.length;
                        }

                        @Override
                        public Map.Entry<String, Attribution> next() {
                            if (next >= paths.length) {
                                throw new NoSuchElementException();
                            }
                            int slot = next++;
                            return Map.entry(paths[slot], attribution(slot));
                        }
                    };
                }

                @Override
                public int size() {
                    return paths.length;
                }
            };
        }
    }
}
