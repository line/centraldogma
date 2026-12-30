/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.linecorp.centraldogma.server.internal.storage.repository.git;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.ImmutableList;

import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.ChangeConflictException;
import com.linecorp.centraldogma.common.Revision;

/**
 * Makes sure that applying many changes at once has the same outcome as applying them one by one.
 */
class DefaultChangesApplierTest {

    // The paths are chosen so that a file and a directory often overlap, e.g. '/a' and '/a/b'.
    // '/a-b' and '/a.txt' are sorted between '/a' and '/a/b'.
    private static final List<String> PATHS = ImmutableList.of(
            "/a", "/a-b", "/a.txt", "/a/b", "/a/b/c", "/a/b/c.json", "/a/c.json", "/a0", "/b", "/b/a",
            "/b/a.json", "/b/a.yaml", "/b/a/c", "/c.json", "/c.txt", "/c.yaml");

    @TempDir
    static File tempDir;

    private static Repository repo;

    @BeforeAll
    static void setUp() throws IOException {
        repo = new FileRepository(new File(tempDir, "test.git"));
        repo.create(true);
    }

    @AfterAll
    static void tearDown() {
        repo.close();
    }

    @Test
    void chainedRenames() throws Exception {
        assertThat(applyAtOnce(ImmutableList.of("/a", "/b"),
                               ImmutableList.of(Change.ofRename("/a", "/c"),
                                                Change.ofRename("/b", "/a"),
                                                Change.ofRename("/c", "/b"),
                                                Change.ofRemoval("/a"),
                                                Change.ofRename("/b", "/a"))))
                .isEqualTo("5 edits: a=" + blobOf("/a") + '\n');
    }

    @Test
    void conflictWithPendingEdits() {
        final List<String> files = ImmutableList.of("/a", "/b", "/c");
        // Renamed to the file created by the previous change.
        assertThatThrownBy(() -> apply(files, ImmutableList.of(Change.ofRename("/a", "/d"),
                                                               Change.ofRename("/b", "/d"))))
                .isInstanceOf(ChangeConflictException.class)
                .hasMessageContaining("a file exists at the target path");
        // Removed twice.
        assertThatThrownBy(() -> apply(files, ImmutableList.of(Change.ofRemoval("/a"), Change.ofRemoval("/a"))))
                .isInstanceOf(ChangeConflictException.class)
                .hasMessageContaining("non-existent file/directory");
    }

    @Test
    void sameOutcomeAsApplyingOneByOne() throws Exception {
        int numSuccesses = 0;
        int numFailures = 0;
        for (int seed = 0; seed < 30000; seed++) {
            final Random random = new Random(seed);
            final List<String> files = randomFiles(random);
            final List<Change<?>> changes = new ArrayList<>();
            // Skip the changes that conflict in most cases, so that long lists of changes are tested as well.
            final boolean allowConflict = random.nextInt(4) == 0;
            final int numChanges = 1 + random.nextInt(12);
            for (int i = 0; i < numChanges; i++) {
                changes.add(randomChange(random));
                if (!allowConflict && applyOneByOne(files, changes).startsWith("failed")) {
                    changes.remove(changes.size() - 1);
                }
            }

            final String expected = applyOneByOne(files, changes);
            assertThat(applyAtOnce(files, changes))
                    .as("seed: %s, files: %s, changes: %s", seed, files, changes)
                    .isEqualTo(expected);
            if (expected.startsWith("failed")) {
                numFailures++;
            } else {
                numSuccesses++;
            }
        }
        assertThat(numSuccesses).isGreaterThan(1000);
        assertThat(numFailures).isGreaterThan(1000);
    }

    private static List<String> randomFiles(Random random) {
        final List<String> files = new ArrayList<>();
        for (String path : PATHS) {
            // A file and a directory cannot have the same path in a tree.
            if (random.nextBoolean() && files.stream().noneMatch(f -> path.startsWith(f + '/'))) {
                files.add(path);
            }
        }
        return files;
    }

    private static Change<?> randomChange(Random random) {
        final String path = PATHS.get(random.nextInt(PATHS.size()));
        final int type = random.nextInt(10);
        if (type < 4) {
            return Change.ofRemoval(path);
        }
        if (type < 9) {
            return Change.ofRename(path, PATHS.get(random.nextInt(PATHS.size())));
        }
        if (path.endsWith(".json")) {
            return Change.ofJsonUpsert(path, "{\"a\":" + random.nextInt(3) + '}');
        }
        if (path.endsWith(".yaml")) {
            return Change.ofYamlUpsert(path, "a: " + random.nextInt(3));
        }
        // Not a valid JSON, so that renaming it to a JSON file fails.
        return Change.ofTextUpsert(path, "{ " + random.nextInt(3));
    }

    private static String applyAtOnce(List<String> files, List<Change<?>> changes) throws Exception {
        try {
            return apply(files, changes);
        } catch (RuntimeException e) {
            return "failed: " + e;
        }
    }

    private static String apply(List<String> files, List<Change<?>> changes) throws Exception {
        final DirCache dirCache = newDirCache(files);
        return toString(new DefaultChangesApplier(changes).apply(repo, Revision.INIT, null, dirCache),
                        dirCache);
    }

    private static String applyOneByOne(List<String> files, List<Change<?>> changes) throws Exception {
        final DirCache dirCache = newDirCache(files);
        int numEdits = 0;
        try {
            for (Change<?> change : changes) {
                numEdits += new DefaultChangesApplier(ImmutableList.of(change))
                        .apply(repo, Revision.INIT, null, dirCache);
            }
        } catch (RuntimeException e) {
            return "failed: " + e;
        }
        return toString(numEdits, dirCache);
    }

    private static DirCache newDirCache(List<String> files) throws IOException {
        final DirCache dirCache = DirCache.newInCore();
        final DirCacheBuilder builder = dirCache.builder();
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            for (String file : files) {
                final DirCacheEntry entry = new DirCacheEntry(file.substring(1));
                entry.setFileMode(FileMode.REGULAR_FILE);
                entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, contentOf(file)));
                builder.add(entry);
            }
            inserter.flush();
        }
        builder.finish();
        return dirCache;
    }

    private static byte[] contentOf(String file) {
        // Only the content of some files is valid as a JSON or YAML file.
        return (file.hashCode() % 2 == 0 ? "\"" + file + '"' : "{ " + file).getBytes(UTF_8);
    }

    private static String blobOf(String file) throws IOException {
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            return inserter.idFor(Constants.OBJ_BLOB, contentOf(file)).name();
        }
    }

    private static String toString(int numEdits, DirCache dirCache) {
        final StringBuilder buf = new StringBuilder().append(numEdits).append(" edits: ");
        for (int i = 0; i < dirCache.getEntryCount(); i++) {
            final DirCacheEntry entry = dirCache.getEntry(i);
            buf.append(entry.getPathString()).append('=').append(entry.getObjectId().name()).append('\n');
        }
        return buf.toString();
    }
}
