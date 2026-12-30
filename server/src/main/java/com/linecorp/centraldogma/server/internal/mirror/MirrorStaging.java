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

package com.linecorp.centraldogma.server.internal.mirror;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.hash.Hashing;

import com.linecorp.centraldogma.internal.Util;

/**
 * The directory where a mirror keeps the files temporarily before moving them to its local path at once.
 * The files under this directory are hidden from a path pattern unless the pattern starts with
 * {@value #DIRECTORY}, so that users do not see a partially mirrored state.
 *
 * <p>Note that the files are still visible to a Git client that fetches a repository via the Git HTTP service
 * because the service sends the commits as they are.
 */
public final class MirrorStaging {

    /**
     * The absolute path of the staging directory.
     */
    public static final String DIRECTORY = "/.mirror_staging";

    /**
     * The path pattern that matches all files including the staged ones.
     */
    public static final String ALL_PATH_WITH_STAGING = "/**," + DIRECTORY + ',' + DIRECTORY + "/**";

    /**
     * Returns the absolute path of the directory where the mirror with the specified ID keeps the files.
     * An ID that cannot be used as a directory name is hashed because the mirror configurations that were not
     * created with the REST API may have such an ID.
     */
    public static String directoryOf(String mirrorId) {
        final boolean valid = mirrorId.indexOf('/') < 0 && Util.isValidFilePath('/' + mirrorId);
        return DIRECTORY + '/' + (valid ? mirrorId : Hashing.sha256().hashString(mirrorId, UTF_8).toString());
    }

    /**
     * Returns whether the specified absolute path or path pattern is the staging directory or is under it.
     */
    public static boolean contains(String path) {
        return path.startsWith(DIRECTORY) &&
               (path.length() == DIRECTORY.length() || path.charAt(DIRECTORY.length()) == '/');
    }

    private MirrorStaging() {}
}
