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

package com.linecorp.centraldogma.server.internal.mirror;

import static com.linecorp.centraldogma.server.mirror.MirrorUtil.normalizePath;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

import org.eclipse.jgit.ignore.IgnoreNode;
import org.eclipse.jgit.ignore.IgnoreNode.MatchResult;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.cronutils.descriptor.CronDescriptor;
import com.cronutils.model.Cron;
import com.cronutils.model.time.ExecutionTime;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.base.MoreObjects.ToStringHelper;
import com.google.common.collect.ImmutableList;
import com.google.common.hash.Hashing;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryType;
import com.linecorp.centraldogma.common.MirrorException;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.mirror.Mirror;
import com.linecorp.centraldogma.server.mirror.MirrorDirection;
import com.linecorp.centraldogma.server.mirror.MirrorFileValidator;
import com.linecorp.centraldogma.server.mirror.MirrorResult;
import com.linecorp.centraldogma.server.mirror.MirrorStatus;
import com.linecorp.centraldogma.server.mirror.RepositoryUri;
import com.linecorp.centraldogma.server.storage.repository.Repository;

public abstract class AbstractMirror implements Mirror {

    private static final Logger logger = LoggerFactory.getLogger(AbstractMirror.class);

    private static final CronDescriptor CRON_DESCRIPTOR = CronDescriptor.instance();

    private static final List<MirrorFileValidator> FILE_VALIDATORS;

    static {
        FILE_VALIDATORS = ImmutableList.copyOf(ServiceLoader.load(MirrorFileValidator.class));
        logger.debug("Available {}s: {}", MirrorFileValidator.class.getSimpleName(), FILE_VALIDATORS);
    }

    protected static final Author MIRROR_AUTHOR = new Author("Mirror", "mirror@localhost.localdomain");

    protected static final String MIRROR_STATE_FILE_NAME = "mirror_state.json";
    protected static final String LOCAL_TO_REMOTE_MIRROR_STATE_FILE_NAME = '.' + MIRROR_STATE_FILE_NAME;

    protected enum MirrorDecision {
        RUN,
        SKIP,
        COMPARE_AND_RUN
    }

    private final String id;
    private final boolean enabled;
    private final MirrorDirection direction;
    private final Credential credential;
    private final Repository localRepo;
    private final String localPath;
    private final RepositoryUri remoteUri;
    @Nullable
    private final String gitignore;
    @Nullable
    private final String zone;
    private final boolean preserveRemoteCommitHistory;
    private final boolean publishRemoteCommitTags;
    @Nullable
    private final Cron schedule;
    @Nullable
    private final ExecutionTime executionTime;
    private final long jitterMillis;

    @Nullable
    private final IgnoreNode ignoreNode;

    @Nullable
    private String hashString;

    protected AbstractMirror(String id, boolean enabled, @Nullable Cron schedule, MirrorDirection direction,
                             Credential credential, Repository localRepo, String localPath,
                             RepositoryUri remoteUri, @Nullable String gitignore, @Nullable String zone) {
        this(id, enabled, schedule, direction, credential, localRepo, localPath, remoteUri, gitignore, zone,
             false, false);
    }

    protected AbstractMirror(String id, boolean enabled, @Nullable Cron schedule, MirrorDirection direction,
                             Credential credential, Repository localRepo, String localPath,
                             RepositoryUri remoteUri,
                             @Nullable String gitignore, @Nullable String zone,
                             boolean preserveRemoteCommitHistory, boolean publishRemoteCommitTags) {
        this.id = requireNonNull(id, "id");
        this.enabled = enabled;
        this.direction = requireNonNull(direction, "direction");
        this.credential = requireNonNull(credential, "credential");
        this.localRepo = requireNonNull(localRepo, "localRepo");
        this.localPath = normalizePath(requireNonNull(localPath, "localPath"));
        this.remoteUri = remoteUri;
        this.gitignore = gitignore;
        this.zone = zone;
        this.preserveRemoteCommitHistory = preserveRemoteCommitHistory;
        this.publishRemoteCommitTags = publishRemoteCommitTags;

        if (gitignore != null) {
            ignoreNode = new IgnoreNode();
            try {
                ignoreNode.parse(new ByteArrayInputStream(gitignore.getBytes(UTF_8)));
            } catch (IOException e) {
                throw new IllegalArgumentException("Failed to read gitignore: " + gitignore, e);
            }
        } else {
            ignoreNode = null;
        }

        if (schedule != null) {
            this.schedule = requireNonNull(schedule, "schedule");
            executionTime = ExecutionTime.forCron(this.schedule);

            // Pre-calculate a constant jitter value up to 1 minute for a mirror.
            // Use the properties' hash code so that the same properties result in the same jitter.
            jitterMillis = Math.abs(Objects.hash(this.schedule.asString(), this.direction,
                                                 this.localRepo.parent().name(), this.localRepo.name(),
                                                 this.remoteUri) /
                                    (Integer.MAX_VALUE / 60000));
        } else {
            this.schedule = null;
            executionTime = null;
            jitterMillis = -1;
        }
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public final Cron schedule() {
        return schedule;
    }

    @Override
    public final ZonedDateTime nextExecutionTime(ZonedDateTime lastExecutionTime) {
        return nextExecutionTime(lastExecutionTime, jitterMillis);
    }

    @VisibleForTesting
    ZonedDateTime nextExecutionTime(ZonedDateTime lastExecutionTime, long jitterMillis) {
        requireNonNull(lastExecutionTime, "lastExecutionTime");
        final Optional<ZonedDateTime> next = executionTime.nextExecution(
                lastExecutionTime.minus(jitterMillis, ChronoUnit.MILLIS));
        if (next.isPresent()) {
            return next.get().plus(jitterMillis, ChronoUnit.MILLIS);
        }
        throw new IllegalArgumentException(
                "no next execution time for " + CRON_DESCRIPTOR.describe(schedule) + ", lastExecutionTime: " +
                lastExecutionTime);
    }

    @Override
    public MirrorDirection direction() {
        return direction;
    }

    @Override
    public final Credential credential() {
        return credential;
    }

    @Override
    public final Repository localRepo() {
        return localRepo;
    }

    @Override
    public final String localPath() {
        return localPath;
    }

    @Override
    public RepositoryUri remoteUri() {
        return remoteUri;
    }

    @Nullable
    @Override
    public final String gitignore() {
        return gitignore;
    }

    @Override
    public final boolean enabled() {
        return enabled;
    }

    @Nullable
    @Override
    public String zone() {
        return zone;
    }

    @Override
    public boolean preserveRemoteCommitHistory() {
        return preserveRemoteCommitHistory;
    }

    @Override
    public boolean publishRemoteCommitTags() {
        return publishRemoteCommitTags;
    }

    @Override
    public final MirrorResult mirror(File workDir, CommandExecutor executor, int maxNumFiles,
                                     long maxNumBytes, Instant triggeredTime) {
        try {
            switch (direction()) {
                case LOCAL_TO_REMOTE:
                    return mirrorLocalToRemote(workDir, maxNumFiles, maxNumBytes, triggeredTime);
                case REMOTE_TO_LOCAL:
                    return mirrorRemoteToLocal(workDir, executor, maxNumFiles, maxNumBytes, triggeredTime);
                default:
                    throw new Error("Should never reach here");
            }
        } catch (InterruptedException e) {
            // Propagate the interruption.
            Thread.currentThread().interrupt();
            throw new MirrorException(e);
        } catch (MirrorException e) {
            throw e;
        } catch (Exception e) {
            final String message = e.getMessage();
            if (message != null) {
                throw new MirrorException(message, e);
            } else {
                throw new MirrorException(e);
            }
        }
    }

    protected abstract MirrorResult mirrorLocalToRemote(
            File workDir, int maxNumFiles, long maxNumBytes, Instant triggeredTime) throws Exception;

    protected abstract MirrorResult mirrorRemoteToLocal(
            File workDir, CommandExecutor executor, int maxNumFiles, long maxNumBytes, Instant triggeredTime)
            throws Exception;

    protected final MirrorResult newMirrorResult(MirrorStatus mirrorStatus, @Nullable String description,
                                                 Instant triggeredTime) {
        return new MirrorResult(id, localRepo.parent().name(), localRepo.name(), mirrorStatus, description,
                                triggeredTime, Instant.now(), zone);
    }

    @Nullable
    protected final IgnoreNode ignoreNode() {
        return ignoreNode;
    }

    /**
     * Validates the given changes using all registered {@link MirrorFileValidator}s before they are
     * committed. Mirror state files are excluded from validation.
     *
     * @throws MirrorException if any change fails validation
     */
    protected final void validateChanges(Map<String, Change<?>> changes) {
        if (FILE_VALIDATORS.isEmpty()) {
            return;
        }
        final List<String> errors = new ArrayList<>();
        for (Change<?> change : changes.values()) {
            validateChange(change, errors);
        }
        throwIfInvalid(errors);
    }

    /**
     * Validates the given change and adds the messages of the failures to the specified {@code errors}.
     * This is useful when the changes are too large to be kept in the memory together.
     */
    protected final void validateChange(Change<?> change, List<String> errors) {
        // Skip mirror state files — they are internal bookkeeping, not user content.
        if (change.path().endsWith(MIRROR_STATE_FILE_NAME)) {
            return;
        }
        final String projectName = localRepo().parent().name();
        final String repoName = localRepo().name();
        for (MirrorFileValidator validator : FILE_VALIDATORS) {
            try {
                validator.validate(projectName, repoName, change);
            } catch (MirrorException e) {
                errors.add(e.getMessage());
            }
        }
    }

    /**
     * Throws a {@link MirrorException} if the specified {@code errors} is not empty.
     */
    protected final void throwIfInvalid(List<String> errors) {
        if (errors.isEmpty()) {
            return;
        }
        final String projectName = localRepo().parent().name();
        final String repoName = localRepo().name();
        throw new MirrorException(
                "Mirror validation failed for '" + projectName + '/' + repoName + "':\n" +
                String.join("\n", errors));
    }

    /**
     * Filters the entries using gitignore patterns and removes the files staged by other mirrors.
     * The entries should be sorted by path so that directory entries come before their children.
     */
    protected final Map<String, Entry<?>> filterByGitignore(Map<String, Entry<?>> entries, String basePath) {
        if (ignoreNode == null) {
            // Return a mutable copy because callers may modify the returned map.
            final Map<String, Entry<?>> copy = new HashMap<>(entries);
            copy.keySet().removeIf(MirrorStaging::contains);
            return copy;
        }
        final Map<String, Entry<?>> result = new HashMap<>(entries.size());
        String lastIgnoredDirectory = null;
        for (Map.Entry<String, Entry<?>> entry : entries.entrySet()) {
            final String path = entry.getKey();
            if (MirrorStaging.contains(path)) {
                continue;
            }
            final boolean isDirectory = entry.getValue().type() == EntryType.DIRECTORY;
            final String relativePath = path.substring(basePath.length());
            final MatchResult ignoreResult = ignoreNode.isIgnored(relativePath, isDirectory);
            if (ignoreResult == MatchResult.IGNORED) {
                if (isDirectory) {
                    lastIgnoredDirectory = path.endsWith("/") ? path : path + '/';
                }
                continue;
            }
            if (ignoreResult == MatchResult.CHECK_PARENT) {
                if (lastIgnoredDirectory != null && path.startsWith(lastIgnoredDirectory)) {
                    continue;
                }
            }
            result.put(path, entry.getValue());
        }
        return result;
    }

    String hashString() {
        if (hashString != null) {
            return hashString;
        }
        return hashString = Hashing.sha256().hashString(toString(), UTF_8).toString();
    }

    @Override
    public String toString() {
        final ToStringHelper helper = MoreObjects.toStringHelper("")
                                                 .omitNullValues()
                                                 .add("direction", direction)
                                                 .add("localProj", localRepo.parent().name())
                                                 .add("localRepo", localRepo.name())
                                                 .add("localPath", localPath)
                                                 .add("remoteUri", remoteUri)
                                                 .add("gitignore", gitignore)
                                                 .add("credential", credential);
        if (schedule != null) {
            helper.add("schedule", CronDescriptor.instance().describe(schedule));
        }
        // Omit disabled options because changing the existing configuration hash triggers mirroring.
        if (preserveRemoteCommitHistory) {
            helper.add("preserveRemoteCommitHistory", true);
        }
        if (publishRemoteCommitTags) {
            helper.add("publishRemoteCommitTags", true);
        }
        return helper.toString();
    }
}
