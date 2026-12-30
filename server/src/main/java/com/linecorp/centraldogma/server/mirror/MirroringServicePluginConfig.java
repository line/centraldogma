/*
 * Copyright 2024 LINE Corporation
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
package com.linecorp.centraldogma.server.mirror;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableMap;

import com.linecorp.centraldogma.server.plugin.AbstractPluginConfig;

/**
 * A mirroring service plugin configuration.
 */
public final class MirroringServicePluginConfig extends AbstractPluginConfig {

    public static final MirroringServicePluginConfig INSTANCE =
            new MirroringServicePluginConfig(true, null, null, null, false, null);

    static final int DEFAULT_NUM_MIRRORING_THREADS = 16;
    static final int DEFAULT_MAX_NUM_FILES_PER_MIRROR = 8192;
    static final long DEFAULT_MAX_NUM_BYTES_PER_MIRROR = 32 * 1048576; // 32 MiB
    static final int DEFAULT_MAX_NUM_FILES_PER_STAGED_MIRROR = 65536;
    static final long DEFAULT_MAX_NUM_BYTES_PER_STAGED_MIRROR = 256 * 1048576; // 256 MiB

    private final int numMirroringThreads;
    private final int maxNumFilesPerMirror;
    private final long maxNumBytesPerMirror;
    private final boolean zonePinned;
    private final boolean runMigration;
    private final Map<String, List<String>> trustedHostKeys;
    private final boolean stagedMirroringEnabled;
    private final int maxNumFilesPerStagedMirror;
    private final long maxNumBytesPerStagedMirror;

    /**
     * Creates a new instance.
     */
    public MirroringServicePluginConfig(boolean enabled) {
        this(enabled, null, null, null, false, null);
    }

    /**
     * Creates a new instance.
     */
    public MirroringServicePluginConfig(@Nullable Boolean enabled,
                                        @Nullable Integer numMirroringThreads,
                                        @Nullable Integer maxNumFilesPerMirror,
                                        @Nullable Long maxNumBytesPerMirror,
                                        boolean zonePinned) {
        this(enabled, numMirroringThreads, maxNumFilesPerMirror, maxNumBytesPerMirror, zonePinned, null);
    }

    /**
     * Creates a new instance.
     */
    public MirroringServicePluginConfig(@Nullable Boolean enabled,
                                        @Nullable Integer numMirroringThreads,
                                        @Nullable Integer maxNumFilesPerMirror,
                                        @Nullable Long maxNumBytesPerMirror,
                                        boolean zonePinned,
                                        @Nullable Map<String, List<String>> trustedHostKeys) {
        this(enabled, numMirroringThreads, maxNumFilesPerMirror, maxNumBytesPerMirror, zonePinned,
             trustedHostKeys, false, null, null);
    }

    /**
     * Creates a new instance.
     */
    @JsonCreator
    public MirroringServicePluginConfig(
            @JsonProperty("enabled") @Nullable Boolean enabled,
            @JsonProperty("numMirroringThreads") @Nullable Integer numMirroringThreads,
            @JsonProperty("maxNumFilesPerMirror") @Nullable Integer maxNumFilesPerMirror,
            @JsonProperty("maxNumBytesPerMirror") @Nullable Long maxNumBytesPerMirror,
            @JsonProperty("zonePinned") boolean zonePinned,
            @JsonProperty("trustedHostKeys") @Nullable Map<String, List<String>> trustedHostKeys,
            @JsonProperty("stagedMirroringEnabled") boolean stagedMirroringEnabled,
            @JsonProperty("maxNumFilesPerStagedMirror") @Nullable Integer maxNumFilesPerStagedMirror,
            @JsonProperty("maxNumBytesPerStagedMirror") @Nullable Long maxNumBytesPerStagedMirror) {
        super(enabled);
        this.numMirroringThreads = firstNonNull(numMirroringThreads, DEFAULT_NUM_MIRRORING_THREADS);
        checkArgument(this.numMirroringThreads > 0,
                      "numMirroringThreads: %s (expected: > 0)", this.numMirroringThreads);
        this.maxNumFilesPerMirror = firstNonNull(maxNumFilesPerMirror, DEFAULT_MAX_NUM_FILES_PER_MIRROR);
        checkArgument(this.maxNumFilesPerMirror > 0,
                      "maxNumFilesPerMirror: %s (expected: > 0)", this.maxNumFilesPerMirror);
        this.maxNumBytesPerMirror = firstNonNull(maxNumBytesPerMirror, DEFAULT_MAX_NUM_BYTES_PER_MIRROR);
        checkArgument(this.maxNumBytesPerMirror > 0,
                      "maxNumBytesPerMirror: %s (expected: > 0)", this.maxNumBytesPerMirror);
        this.zonePinned = zonePinned;
        if (trustedHostKeys != null) {
            final ImmutableMap.Builder<String, List<String>> builder = ImmutableMap.builder();
            trustedHostKeys.forEach(
                    (host, keys) ->
                            builder.put(host.trim(), keys.stream()
                                                         .map(String::trim)
                                                         .collect(toImmutableList())));
            this.trustedHostKeys = builder.build();
        } else {
            this.trustedHostKeys = ImmutableMap.of();
        }
        this.stagedMirroringEnabled = stagedMirroringEnabled;
        this.maxNumFilesPerStagedMirror =
                firstNonNull(maxNumFilesPerStagedMirror,
                             Math.max(DEFAULT_MAX_NUM_FILES_PER_STAGED_MIRROR, this.maxNumFilesPerMirror));
        checkArgument(this.maxNumFilesPerStagedMirror > 0,
                      "maxNumFilesPerStagedMirror: %s (expected: > 0)", this.maxNumFilesPerStagedMirror);
        this.maxNumBytesPerStagedMirror =
                firstNonNull(maxNumBytesPerStagedMirror,
                             Math.max(DEFAULT_MAX_NUM_BYTES_PER_STAGED_MIRROR, this.maxNumBytesPerMirror));
        checkArgument(this.maxNumBytesPerStagedMirror > 0,
                      "maxNumBytesPerStagedMirror: %s (expected: > 0)", this.maxNumBytesPerStagedMirror);
        if (stagedMirroringEnabled) {
            checkArgument(this.maxNumFilesPerStagedMirror >= this.maxNumFilesPerMirror,
                          "maxNumFilesPerStagedMirror: %s (expected: >= maxNumFilesPerMirror: %s)",
                          this.maxNumFilesPerStagedMirror, this.maxNumFilesPerMirror);
            checkArgument(this.maxNumBytesPerStagedMirror >= this.maxNumBytesPerMirror,
                          "maxNumBytesPerStagedMirror: %s (expected: >= maxNumBytesPerMirror: %s)",
                          this.maxNumBytesPerStagedMirror, this.maxNumBytesPerMirror);
        }
        runMigration = true;
    }

    /**
     * Creates a new instance.
     *
     * @deprecated Use {@link #MirroringServicePluginConfig(Boolean, Integer, Integer, Long, boolean)} instead.
     */
    @Deprecated
    public MirroringServicePluginConfig(
            @Nullable boolean enabled,
            @Nullable Integer numMirroringThreads,
            @Nullable Integer maxNumFilesPerMirror,
            @Nullable Long maxNumBytesPerMirror,
            boolean zonePinned,
            boolean runMigration) {
        super(enabled);
        this.numMirroringThreads = firstNonNull(numMirroringThreads, DEFAULT_NUM_MIRRORING_THREADS);
        this.maxNumFilesPerMirror = firstNonNull(maxNumFilesPerMirror, DEFAULT_MAX_NUM_FILES_PER_MIRROR);
        this.maxNumBytesPerMirror = firstNonNull(maxNumBytesPerMirror, DEFAULT_MAX_NUM_BYTES_PER_MIRROR);
        this.zonePinned = zonePinned;
        this.runMigration = runMigration;
        this.trustedHostKeys = ImmutableMap.of();
        stagedMirroringEnabled = false;
        maxNumFilesPerStagedMirror = DEFAULT_MAX_NUM_FILES_PER_STAGED_MIRROR;
        maxNumBytesPerStagedMirror = DEFAULT_MAX_NUM_BYTES_PER_STAGED_MIRROR;
    }

    /**
     * Returns the number of mirroring threads.
     */
    @JsonProperty
    public int numMirroringThreads() {
        return numMirroringThreads;
    }

    /**
     * Returns the maximum allowed number of files per mirror.
     */
    @JsonProperty
    public int maxNumFilesPerMirror() {
        return maxNumFilesPerMirror;
    }

    /**
     * Returns the maximum allowed number of bytes per mirror.
     */
    @JsonProperty
    public long maxNumBytesPerMirror() {
        return maxNumBytesPerMirror;
    }

    /**
     * Returns whether a {@link Mirror} is pinned to a specific zone.
     */
    @JsonProperty("zonePinned")
    public boolean zonePinned() {
        return zonePinned;
    }

    /**
     * Returns the globally trusted SSH host key fingerprints, keyed by hostname.
     */
    @JsonProperty("trustedHostKeys")
    public Map<String, List<String>> trustedHostKeys() {
        return trustedHostKeys;
    }

    /**
     * Returns whether a Git-to-CD mirror whose changes exceed {@link #maxNumFilesPerMirror()} or
     * {@link #maxNumBytesPerMirror()} is mirrored with multiple commits via a staging directory. If disabled,
     * such a mirror is rejected. Must be enabled only after all replicas are upgraded to the version that
     * supports this property, because the older versions do not hide the staged files.
     */
    @JsonProperty("stagedMirroringEnabled")
    public boolean stagedMirroringEnabled() {
        return stagedMirroringEnabled;
    }

    /**
     * Returns the maximum allowed number of files added or modified by a staged mirroring. The limit is applied
     * to each remote commit if the remote commit history is preserved.
     */
    @JsonProperty("maxNumFilesPerStagedMirror")
    public int maxNumFilesPerStagedMirror() {
        return maxNumFilesPerStagedMirror;
    }

    /**
     * Returns the maximum allowed number of bytes added or modified by a staged mirroring. The limit is applied
     * to each remote commit if the remote commit history is preserved.
     */
    @JsonProperty("maxNumBytesPerStagedMirror")
    public long maxNumBytesPerStagedMirror() {
        return maxNumBytesPerStagedMirror;
    }

    /**
     * Returns whether the migration should be run.
     *
     * @deprecated Will be removed after the migration is done.
     */
    @Deprecated
    public boolean runMigration() {
        return runMigration;
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                          .add("numMirroringThreads", numMirroringThreads)
                          .add("maxNumFilesPerMirror", maxNumFilesPerMirror)
                          .add("maxNumBytesPerMirror", maxNumBytesPerMirror)
                          .add("zonePinned", zonePinned)
                          .add("trustedHostKeys", trustedHostKeys)
                          .add("stagedMirroringEnabled", stagedMirroringEnabled)
                          .add("maxNumFilesPerStagedMirror", maxNumFilesPerStagedMirror)
                          .add("maxNumBytesPerStagedMirror", maxNumBytesPerStagedMirror)
                          .toString();
    }
}
