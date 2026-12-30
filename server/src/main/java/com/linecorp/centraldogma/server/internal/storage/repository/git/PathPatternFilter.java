/*
 * Copyright 2017 LINE Corporation
 *
 * LINE Corporation licenses this file to you under the Apache License,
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

import static com.linecorp.centraldogma.internal.Util.validatePathPattern;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.jspecify.annotations.Nullable;

import com.linecorp.centraldogma.server.internal.mirror.MirrorStaging;
import com.linecorp.centraldogma.server.storage.repository.Repository;

final class PathPatternFilter extends TreeFilter {

    // Without the leading '/'.
    private static final byte[] STAGING_DIRECTORY = MirrorStaging.DIRECTORY.substring(1).getBytes(UTF_8);

    private static final Pattern SPLIT = Pattern.compile("\\s*,\\s*");

    private static final ThreadLocal<LruMap<String, PathPatternFilter>> filterCache =
            LruMap.newThreadLocal(512);

    private static final ThreadLocal<LruMap<String, Pattern>> regexCache = LruMap.newThreadLocal(1024);

    // Do not cache a long pattern, such as a list of many file paths, which is unlikely to be used again.
    private static final int MAX_CACHED_PATTERN_LENGTH = 8192;

    static PathPatternFilter of(String pathPattern) {
        if (pathPattern.length() > MAX_CACHED_PATTERN_LENGTH) {
            return new PathPatternFilter(pathPattern);
        }

        final LruMap<String, PathPatternFilter> map = filterCache.get();
        PathPatternFilter f = map.get(pathPattern);
        if (f == null) {
            f = new PathPatternFilter(pathPattern);
            map.put(pathPattern, f);
        }

        return f;
    }

    // null if all paths match except the staged files of mirrors.
    @Nullable
    private final Pattern[] pathPatterns;
    // The patterns that explicitly specify the staging directory of mirrors. Only these can match the files
    // under the directory.
    private final Pattern[] stagingPathPatterns;
    private final boolean specifiesStaging;
    // The paths without a wildcard, which are looked up at once instead of being matched one by one.
    // The leading '/' is stripped.
    private final Set<String> exactPaths = new HashSet<>();
    private final String pathPattern;

    private PathPatternFilter(String pathPattern) {
        validatePathPattern(pathPattern, "pathPattern");

        final String[] pathPatterns = SPLIT.split(pathPattern);
        final StringBuilder pathPatternBuf = new StringBuilder(pathPattern.length());
        final List<Pattern> compiledPathPatterns = new ArrayList<>(pathPatterns.length);
        final List<Pattern> compiledStagingPathPatterns = new ArrayList<>();
        final StringBuilder stagingPathPatternBuf = new StringBuilder();
        boolean matchAll = false;
        for (String p: pathPatterns) {
            if (Repository.ALL_PATH.equals(p)) {
                matchAll = true;
                continue;
            }

            if (p.isEmpty()) {
                continue;
            }

            final String normalized = normalize(p);
            final boolean staging = MirrorStaging.contains(normalized);
            if (staging) {
                stagingPathPatternBuf.append(',').append(normalized);
            } else if (matchAll) {
                // Matched by '/**' already.
                continue;
            }
            if (normalized.isEmpty() || normalized.indexOf('*') >= 0) {
                (staging ? compiledStagingPathPatterns : compiledPathPatterns).add(compile(normalized));
            } else {
                exactPaths.add(normalized.substring(1));
            }
            pathPatternBuf.append(normalized).append(',');
        }

        if (matchAll) {
            this.pathPatterns = null;
            this.pathPattern = "/**" + stagingPathPatternBuf;
        } else {
            if (pathPatternBuf.length() == 0) {
                throw new IllegalArgumentException("pathPattern is empty.");
            }

            this.pathPatterns = compiledPathPatterns.toArray(new Pattern[compiledPathPatterns.size()]);
            this.pathPattern = pathPatternBuf.substring(0, pathPatternBuf.length() - 1);
        }
        stagingPathPatterns = compiledStagingPathPatterns.toArray(new Pattern[0]);
        specifiesStaging = stagingPathPatternBuf.length() > 0;
    }

    private static String normalize(String p) {
        String normalized;
        if (p.charAt(0) != '/') {
            normalized = "/**/" + p;
        } else {
            normalized = p;
        }

        // The path given in match() does not have a trailing '/' for directories.
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static Pattern compile(final String pathPattern) {
        if (pathPattern.isEmpty()) {
            throw new IllegalArgumentException("contains an empty path pattern");
        }

        final Map<String, Pattern> map = regexCache.get();
        Pattern compiled = map.get(pathPattern);
        if (compiled == null) {
            compiled = compileUncached(pathPattern);
            map.put(pathPattern, compiled);
        }

        return compiled;
    }

    private static Pattern compileUncached(String pathPattern) {
        if (pathPattern.charAt(0) != '/') {
            pathPattern = "/**/" + pathPattern;
        }

        final int pathPatternLen = pathPattern.length();
        final StringBuilder buf = new StringBuilder(pathPatternLen).append('^');
        int asterisks = 0;
        char beforeAsterisk = '/';

        for (int i = 1; i < pathPatternLen; i++) { // Start from '1' to skip the first '/'.
            final char c = pathPattern.charAt(i);
            if (c == '*') {
                asterisks++;
                if (asterisks > 2) {
                    throw new IllegalArgumentException(
                            "contains a path pattern with invalid wildcard characters: " + pathPattern +
                            " (only * and ** are allowed)");
                }
                continue;
            }

            switch (asterisks) {
            case 1:
                // Handle '/*/' specially.
                if (beforeAsterisk == '/' && c == '/') {
                    buf.append("[^/]+");
                } else {
                    buf.append("[^/]*");
                }
                break;
            case 2:
                // Handle '/**/' specially.
                if (beforeAsterisk == '/' && c == '/') {
                    buf.append("(?:.+/)?");
                    asterisks = 0;
                    beforeAsterisk = c;
                    continue;
                }

                buf.append(".*");
                break;
            }

            asterisks = 0;
            beforeAsterisk = c;

            switch (c) {
            case '\\':
            case '.':
            case '^':
            case '$':
            case '?':
            case '+':
            case '{':
            case '}':
            case '[':
            case ']':
            case '(':
            case ')':
            case '|':
                buf.append('\\');
                buf.append(c);
                break;
            default:
                buf.append(c);
            }
        }

        // Handle the case where the pattern ends with asterisk(s).
        switch (asterisks) {
        case 1:
            if (beforeAsterisk == '/') {
                // '/*<END>'
                buf.append("[^/]+");
            } else {
                buf.append("[^/]*");
            }
            break;
        case 2:
            buf.append(".*");
            break;
        }

        return Pattern.compile(buf.append('$').toString());
    }

    @Override
    public boolean include(TreeWalk walker) {
        if (walker.isSubtree()) {
            return !hidesSubtree(walker);
        }

        return matches(walker);
    }

    /**
     * Returns whether the current subtree can be skipped because it only has the staged files of mirrors
     * that the path pattern does not specify.
     */
    boolean hidesSubtree(TreeWalk walker) {
        return !specifiesStaging && isStaged(walker);
    }

    private static boolean isStaged(TreeWalk walker) {
        return walker.isPathPrefix(STAGING_DIRECTORY, STAGING_DIRECTORY.length) == 0;
    }

    public boolean matches(TreeWalk walker) {
        final Pattern[] patterns = isStaged(walker) ? stagingPathPatterns : pathPatterns;
        return patterns == null || matches(patterns, walker.getPathString());
    }

    public boolean matches(String path) {
        if (path.charAt(0) != '/') {
            path = '/' + path;
        }
        final Pattern[] patterns = MirrorStaging.contains(path) ? stagingPathPatterns : pathPatterns;
        // Strip the leading '/' since the patterns were compiled without it.
        return patterns == null || matches(patterns, path.substring(1));
    }

    private boolean matches(Pattern[] patterns, String path) {
        if (exactPaths.contains(path)) {
            return true;
        }

        for (Pattern p: patterns) {
            if (p.matcher(path).matches()) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns whether the path pattern contains {@code "/**"}. Note that {@link #matches(String)} still
     * returns {@code false} for the staged files of mirrors.
     */
    public boolean matchesAll() {
        return pathPatterns == null;
    }

    @Override
    public boolean shouldBeRecursive() {
        return true;
    }

    @Override
    @SuppressWarnings("CloneInNonCloneableClass")
    public PathPatternFilter clone() {
        return this;
    }

    @Override
    public int hashCode() {
        return pathPattern.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof PathPatternFilter)) {
            return false;
        }

        if (this == obj) {
            return true;
        }

        return pathPattern.equals(((PathPatternFilter) obj).pathPattern);
    }

    @Override
    public String toString() {
        return pathPattern;
    }
}
