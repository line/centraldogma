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

import java.util.Map;
import java.util.TreeMap;

import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEditor.DeletePath;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.jspecify.annotations.Nullable;

import com.linecorp.centraldogma.server.internal.storage.repository.git.AbstractChangesApplier.CopyOldEntry;

/**
 * Collects the removals and the renames of files so that they are applied to a {@link DirCache} at once.
 * A {@link DirCacheEditor} rewrites all entries of a {@link DirCache} whenever it finishes, so applying the
 * changes one by one takes the time proportional to the number of the changes multiplied by the number of the
 * files in a repository.
 *
 * <p>The outcome must be the same as that of applying the changes one by one, because the replicas which run
 * different versions must build the same tree from the same changes.
 */
final class PendingPathEdits {

    private final DirCache dirCache;

    /**
     * The final state of the edited paths. A {@code null} value means that the file was removed.
     */
    private final TreeMap<String, @Nullable DirCacheEntry> edits = new TreeMap<>();

    PendingPathEdits(DirCache dirCache) {
        this.dirCache = dirCache;
    }

    /**
     * Returns the entry at the specified path, with the pending edits taken into account.
     */
    @Nullable
    DirCacheEntry getEntry(String path) {
        final DirCacheEntry edited = edits.get(path);
        if (edited != null || edits.containsKey(path)) {
            return edited;
        }
        return dirCache.getEntry(path);
    }

    void remove(String path) {
        edits.put(path, null);
    }

    void rename(String oldPath, String newPath, DirCacheEntry oldEntry) {
        // Create the entry first because an exception is raised if the new path is not valid.
        final DirCacheEntry newEntry = new DirCacheEntry(newPath);
        newEntry.setFileMode(oldEntry.getFileMode());
        newEntry.setObjectId(oldEntry.getObjectId());
        edits.put(oldPath, null);
        edits.put(newPath, newEntry);
    }

    /**
     * Returns whether a file at the specified path may take the place of a directory, or may be placed under
     * the path of another file. {@link DirCacheEditor} removes the overlapping files in such a case, so
     * the change must not be merged with others. This method may return {@code true} although all the files in
     * the directory were removed by the pending edits.
     */
    boolean mayOverlap(String path) {
        for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
            if (getEntry(path.substring(0, i)) != null) {
                return true;
            }
        }

        final String dir = path + '/';
        final String pendingPath = edits.ceilingKey(dir);
        if (pendingPath != null && pendingPath.startsWith(dir)) {
            return true;
        }
        // A negative value is returned with the insertion point if there is no such an entry,
        // and an entry never ends with '/'.
        final int index = -(dirCache.findEntry(dir) + 1);
        return index < dirCache.getEntryCount() &&
               dirCache.getEntry(index).getPathString().startsWith(dir);
    }

    /**
     * Applies the pending edits to the {@link DirCache}.
     */
    void flush() {
        if (edits.isEmpty()) {
            return;
        }

        final DirCacheEditor editor = dirCache.editor();
        for (Map.Entry<String, @Nullable DirCacheEntry> edit : edits.entrySet()) {
            final DirCacheEntry entry = edit.getValue();
            editor.add(entry != null ? new CopyOldEntry(edit.getKey(), entry)
                                     : new DeletePath(edit.getKey()));
        }
        editor.finish();
        edits.clear();
    }
}
