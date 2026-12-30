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

import static com.linecorp.centraldogma.server.storage.repository.FindOptions.FIND_ALL_WITHOUT_CONTENT;
import static com.linecorp.centraldogma.server.storage.repository.FindOptions.FIND_ALL_WITH_CONTENT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.eclipse.jgit.lib.Constants.OBJECT_ID_ABBREV_STRING_LENGTH;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.RemoteSetUrlCommand;
import org.eclipse.jgit.api.RemoteSetUrlCommand.UriType;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEditor.DeletePath;
import org.eclipse.jgit.dircache.DirCacheEditor.PathEdit;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.errors.PackProtocolException;
import org.eclipse.jgit.ignore.IgnoreNode.MatchResult;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.RefUpdate.Result;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.treewalk.NameConflictTreeWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.cronutils.model.Cron;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.TreeNode;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.CentralDogmaException;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.ChangeConflictException;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryType;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.MirrorException;
import com.linecorp.centraldogma.common.RedundantChangeException;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.internal.Util;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.mirror.MirrorDirection;
import com.linecorp.centraldogma.server.mirror.MirrorResult;
import com.linecorp.centraldogma.server.mirror.MirrorStatus;
import com.linecorp.centraldogma.server.mirror.RepositoryUri;
import com.linecorp.centraldogma.server.mirror.git.GitMirrorException;
import com.linecorp.centraldogma.server.storage.StorageException;
import com.linecorp.centraldogma.server.storage.repository.Repository;

abstract class AbstractGitMirror extends AbstractMirror {

    private static final Logger logger = LoggerFactory.getLogger(AbstractGitMirror.class);

    private static final Pattern CR = Pattern.compile("\r", Pattern.LITERAL);

    private static final byte[] EMPTY_BYTE = new byte[0];

    private static final int GIT_TIMEOUT_SECS = 60;

    // Bound the initial shallow fetch; later runs fetch every commit after the previous remote head.
    private static final int INITIAL_FETCH_DEPTH = 50;

    // The maximum number of retries when a commit unrelated with the mirror is pushed during staging.
    private static final int MAX_STAGING_RETRIES = 10;

    // Bound the contents loaded at once when comparing all files with the local repository.
    private static final int COMPARE_BATCH_FILES = 1024;
    private static final long COMPARE_BATCH_BYTES = 4 * 1048576; // 4 MiB

    private static final String HEAD_REF_MASTER = Constants.R_HEADS + Constants.MASTER;

    private final String stagingDir;
    private boolean stagingEnabled;
    private int maxNumStagedFiles;
    private long maxNumStagedBytes;

    AbstractGitMirror(String id, boolean enabled, @Nullable Cron schedule, MirrorDirection direction,
                      Credential credential, Repository localRepo, String localPath,
                      RepositoryUri remoteUri, @Nullable String gitignore, @Nullable String zone,
                      boolean preserveRemoteCommitHistory, boolean publishRemoteCommitTags) {
        super(id, enabled, schedule, direction, credential, localRepo, localPath, remoteUri, gitignore, zone,
              preserveRemoteCommitHistory, publishRemoteCommitTags);
        stagingDir = MirrorStaging.directoryOf(id);
    }

    GitWithAuth openGit(File workDir,
                        URIish remoteUri,
                        Consumer<TransportCommand<?, ?>> configurator) throws IOException, GitAPIException {
        // Create a unique directory name to avoid conflicts with other mirroring tasks.
        final String dirName = localRepo().parent().name() + '-' + localRepo().name() + '-' + id();
        // Now create and open the repository.
        final File repoDir = new File(workDir, dirName);
        final GitWithAuth git = new GitWithAuth(this, repoDir, remoteUri, configurator);
        boolean success = false;
        try {
            // Set the remote URLs.
            final RemoteSetUrlCommand remoteSetUrl = git.remoteSetUrl();
            remoteSetUrl.setRemoteName(Constants.DEFAULT_REMOTE_NAME);
            remoteSetUrl.setRemoteUri(remoteUri);

            remoteSetUrl.setUriType(UriType.FETCH);
            remoteSetUrl.call();

            remoteSetUrl.setUriType(UriType.PUSH);
            remoteSetUrl.call();

            // XXX(trustin): Do not garbage-collect a Git repository while the server is serving the clients
            //               because GC can incur large amount of disk writes that slow the server.
            //               Ideally, we could introduce some sort of maintenance mode.
            // Keep things clean.
            //git.gc().call();

            success = true;
            return git;
        } finally {
            if (!success) {
                git.close();
            }
        }
    }

    /**
     * Returns whether the files under the local path are exactly what the previous mirroring produced from
     * {@link MirrorState#remoteRevision()} with the current configuration. If {@code true}, applying the
     * difference between the previous and the current remote commit is enough to synchronize the local
     * repository.
     */
    private boolean isLocalIntact(@Nullable MirrorState oldMirrorState) {
        if (oldMirrorState == null) {
            // There's no previous mirror state.
            return false;
        }
        if (!hashString().equals(oldMirrorState.configHash())) {
            // Configurations are changed.
            return false;
        }
        if (oldMirrorState.remoteRevision() == null || oldMirrorState.localRevision() == null) {
            // A legacy mirror state file.
            return false;
        }

        try {
            // The mirror state keeps the local head right before the mirroring commit.
            final Revision mirroredRev = new Revision(oldMirrorState.localRevision()).forward(1);
            // This compares the trees only and does not read the contents.
            return localRepo().findLatestRevision(mirroredRev, localPath() + "**").join() == null;
        } catch (CompletionException | CentralDogmaException | IllegalArgumentException e) {
            logger.debug("Failed to check the local changes since the last mirroring: {}", oldMirrorState, e);
            return false;
        }
    }

    private MirrorDecision shouldRunLocalToRemote(@Nullable MirrorState oldMirrorState, Revision localHead,
                                                  @Nullable ObjectId previousRemoteCommitId)
            throws IOException {
        if (oldMirrorState == null) {
            // There's no previous mirror state.
            return MirrorDecision.RUN;
        }
        // Run the mirroring if configurations are changed.
        if (!hashString().equals(oldMirrorState.configHash())) {
            return MirrorDecision.RUN;
        }
        if (oldMirrorState.remoteRevision() == null || oldMirrorState.localRevision() == null) {
            // Run the mirror to update the legacy mirror state file.
            return MirrorDecision.RUN;
        }

        if (!localHead.text().equals(oldMirrorState.localRevision())) {
            // The local (source) repository has commits that are not present remotely.
            return MirrorDecision.RUN;
        }

        if (previousRemoteCommitId == null) {
            return MirrorDecision.COMPARE_AND_RUN;
        }

        if (!previousRemoteCommitId.name().equals(oldMirrorState.remoteRevision())) {
            // Something changed in the mirrored remote repository since the last mirroring.
            final String remotePath = remotePath();
            if ("/".equals(remotePath)) {
                return MirrorDecision.RUN;
            }

            // If the remote path is not the root, check whether there are changes under the remote path only.
            return MirrorDecision.COMPARE_AND_RUN;
        }

        return MirrorDecision.SKIP;
    }

    @Override
    public final void enableStaging(int maxNumFiles, long maxNumBytes) {
        maxNumStagedFiles = maxNumFiles;
        maxNumStagedBytes = maxNumBytes;
        stagingEnabled = true;
    }

    MirrorResult mirrorLocalToRemote(
            GitWithAuth git, int maxNumFiles, long maxNumBytes, Instant triggeredTime)
            throws GitAPIException, IOException {
        // TODO(minwoox): Early return if the remote does not have any updates.
        final Ref headBranchRef = getHeadBranchRef(git);
        final String headBranchRefName = headBranchRef.getName();
        // The head commit and its parent are needed to run the mirroring.
        final ObjectId headCommitId = fetchRemoteHeadAndGetCommitId(git, headBranchRefName, 2);

        final org.eclipse.jgit.lib.Repository gitRepository = git.getRepository();
        final String description;
        try (ObjectReader reader = gitRepository.newObjectReader();
             TreeWalk treeWalk = new TreeWalk(reader);
             RevWalk revWalk = new RevWalk(reader)) {

            final RevCommit headCommit = revWalk.parseCommit(headCommitId);
            ObjectId previousCommitId = null;
            if (headCommit.getParentCount() > 0) {
                final RevCommit previousCommit = headCommit.getParent(0);
                revWalk.parseHeaders(previousCommit);
                previousCommitId = previousCommit.getId();
            }

            // Prepare to traverse the tree. We can get the tree ID by parsing the object ID.
            final ObjectId headTreeId = revWalk.parseTree(headCommitId).getId();
            treeWalk.reset(headTreeId);

            final String mirrorStatePath = remotePath() + LOCAL_TO_REMOTE_MIRROR_STATE_FILE_NAME;
            final Revision localHead = localRepo().normalizeNow(Revision.HEAD);
            final MirrorState oldMirrorState = remoteCurrentMirrorState(reader, treeWalk, mirrorStatePath);

            // Use previousCommitId because a mirroring task itself will create a new commit.
            final MirrorDecision mirrorDecision = shouldRunLocalToRemote(oldMirrorState, localHead,
                                                                         previousCommitId);
            if (mirrorDecision == MirrorDecision.SKIP) {
                // The remote repository is up-to date.
                description = String.format(
                        "The remote repository '%s' already at %s. Local repository: '%s/%s'",
                        remoteUri(), localHead, localRepo().parent().name(), localRepo().name());
                logger.debug(description);
                return newMirrorResult(MirrorStatus.UP_TO_DATE, description, triggeredTime);
            }

            // Reset to traverse the tree from the first.
            treeWalk.reset(headTreeId);

            // The staging area that keeps the entries of the new tree.
            // It starts with the entries of the tree at the current head and then this method will apply
            // the requested changes to build the new tree.
            final DirCache dirCache = DirCache.newInCore();
            final DirCacheBuilder builder = dirCache.builder();
            builder.addTree(EMPTY_BYTE, 0, reader, headTreeId);
            builder.finish();

            try (ObjectInserter inserter = gitRepository.newObjectInserter()) {
                final boolean hasChanges = addModifiedEntryToCache(localHead, dirCache, reader, inserter,
                                                                   treeWalk, maxNumFiles, maxNumBytes);
                if (mirrorDecision == MirrorDecision.COMPARE_AND_RUN && !hasChanges) {
                    description = String.format(
                            "The remote repository '%s' already at %s. Local repository: '%s/%s'",
                            remoteUri(), localHead, localRepo().parent().name(), localRepo().name());
                    logger.debug(description);
                    return newMirrorResult(MirrorStatus.UP_TO_DATE, description, triggeredTime);
                }

                // Add the mirror state file.
                final String configHash = hashString();
                final MirrorState newMirrorState = new MirrorState(localHead.text(),
                                                                   headCommitId.name(),
                                                                   localHead.text(),
                                                                   MirrorDirection.LOCAL_TO_REMOTE,
                                                                   configHash);
                applyPathEdit(
                        dirCache, new InsertText(mirrorStatePath.substring(1), // Strip the leading '/'.
                                                 inserter,
                                                 Jackson.writeValueAsPrettyString(newMirrorState) + '\n'));
            }

            final String summary = "Mirror '" + localRepo().name() + "' at " + localHead +
                                   " to the repository '" + remoteUri() + "'\n";
            description = summary;
            final ObjectId nextCommitId =
                    commit(gitRepository, dirCache, headCommitId, summary);
            logger.info(summary);
            updateRef(gitRepository, revWalk, headBranchRefName, nextCommitId);
        }

        git.push()
           .setRefSpecs(new RefSpec(headBranchRefName))
           .setAtomic(true)
           .setTimeout(GIT_TIMEOUT_SECS)
           .call();
        return newMirrorResult(MirrorStatus.SUCCESS, description, triggeredTime);
    }

    MirrorResult mirrorRemoteToLocal(
            GitWithAuth git, CommandExecutor executor, int maxNumFiles, long maxNumBytes, Instant triggeredTime)
            throws Exception {
        final Ref headBranchRef;
        final ObjectId headCommitId;
        final MirrorState oldMirrorState;
        final Revision localRev = localRepo().normalizeNow(Revision.HEAD);
        final String mirrorStatePath = localPath() + MIRROR_STATE_FILE_NAME;
        final boolean localIntact;
        try {
            headBranchRef = getHeadBranchRef(git);
            oldMirrorState = localCurrentMirrorState(mirrorStatePath, localRev);

            localIntact = isLocalIntact(oldMirrorState);
            // Decide with the advertised commit ID so that an up-to-date repository does not fetch objects.
            if (localIntact &&
                headBranchRef.getObjectId().name().equals(oldMirrorState.remoteRevision())) {
                removeStaleStaging(executor, localRev);
                return newMirrorResultForUpToDate(headBranchRef, triggeredTime);
            }

            final int depth = fetchDepth(preserveRemoteCommitHistory(), git.getRepository(),
                                         headBranchRef.getName(), oldMirrorState);
            // Update the head commit ID again because there's a chance a commit is pushed between the
            // getHeadBranchRef and fetchRemoteHeadAndGetCommitId calls.
            headCommitId = fetchRemoteHeadAndGetCommitId(git, headBranchRef.getName(), depth);
        } catch (Exception e) {
            String message = "Failed to fetch the remote repository '" + git.remoteUri() +
                             "' to the local repository '" + localPath() + "'.";
            if (e.getMessage() != null) {
                message += " (reason: " + e.getMessage() + ')';
            }
            throw new GitMirrorException(message, e);
        }

        final UpstreamCommitPlan plan = readUpstreamCommits(git, oldMirrorState, headCommitId);
        final CommittedUpstreamCommits committed = plan.applyUpstreamCommits(
                executor, mirrorStatePath, localRev,
                localIntact ? previousRemoteCommitId(oldMirrorState) : null, maxNumFiles, maxNumBytes);
        final Revision revision = committed.lastRevision();
        if (revision == null) {
            return newMirrorResultForUpToDate(headBranchRef, triggeredTime);
        }

        final String description;
        if (plan.snapshot()) {
            description = plan.commits().get(0).summary() + ", revision: " + revision.text();
        } else {
            description = "Mirror " + committed.count() + " commit(s) of '" + remoteUri() +
                          "' to the repository '" + localRepo().name() + "', revision: " + revision.text();
        }
        return newMirrorResult(MirrorStatus.SUCCESS, description, triggeredTime);
    }

    @Nullable
    private static ObjectId previousRemoteCommitId(MirrorState oldMirrorState) {
        try {
            return ObjectId.fromString(oldMirrorState.remoteRevision());
        } catch (IllegalArgumentException e) {
            logger.debug("Not a commit ID: {}", oldMirrorState.remoteRevision(), e);
            return null;
        }
    }

    private UpstreamCommitPlan readUpstreamCommits(
            GitWithAuth git, @Nullable MirrorState oldMirrorState, ObjectId headCommitId) throws IOException {
        if (preserveRemoteCommitHistory()) {
            final List<RevCommit> commitsToReplay =
                    commitsToReplay(git, oldMirrorState, headCommitId);
            if (commitsToReplay != null) {
                final ImmutableList.Builder<UpstreamCommit> upstreamCommits =
                        ImmutableList.builderWithExpectedSize(commitsToReplay.size());
                for (RevCommit commit : commitsToReplay) {
                    upstreamCommits.add(new UpstreamCommit(commit.copy(), upstreamAuthor(commit),
                                                           commitSummary(commit), commit.getFullMessage()));
                }
                return new UpstreamCommitPlan(git, upstreamCommits.build(), false);
            }
        }

        try (ObjectReader reader = git.getRepository().newObjectReader();
             RevWalk revWalk = new RevWalk(reader)) {
            final RevCommit headCommit = revWalk.parseCommit(headCommitId);
            final String summary = "Mirror " + reader.abbreviate(headCommitId).name() + ", '" + remoteUri() +
                                   "' to the repository '" + localRepo().name() + '\'';
            return new UpstreamCommitPlan(
                    git,
                    ImmutableList.of(new UpstreamCommit(
                            headCommit.copy(), MIRROR_AUTHOR, summary,
                            generateCommitDetail(headCommit))), true);
        }
    }

    @Nullable
    private List<RevCommit> commitsToReplay(
            GitWithAuth git, @Nullable MirrorState oldMirrorState, ObjectId headCommitId) {
        ObjectId previousCommitId = null;
        if (oldMirrorState != null) {
            final String remoteRevision = oldMirrorState.remoteRevision();
            if (remoteRevision == null) {
                return null;
            }
            try {
                previousCommitId = ObjectId.fromString(remoteRevision);
            } catch (IllegalArgumentException e) {
                logger.debug("Not a commit ID: {}", remoteRevision, e);
                return null;
            }
        }

        try (RevWalk revWalk = new RevWalk(git.getRepository())) {
            final ImmutableList.Builder<RevCommit> commits = ImmutableList.builder();
            RevCommit commit = revWalk.parseCommit(headCommitId);
            while (previousCommitId == null || !commit.equals(previousCommitId)) {
                commits.add(commit);
                if (commit.getParentCount() == 0) {
                    if (previousCommitId != null) {
                        // The previous HEAD is outside the fetched first-parent history.
                        return null;
                    }
                    break;
                }
                commit = revWalk.parseCommit(commit.getParent(0));
            }
            final ImmutableList<RevCommit> commitsToReplay = commits.build().reverse();
            return commitsToReplay.isEmpty() ? null : commitsToReplay;
        } catch (IOException e) {
            logger.warn("Failed to resolve the commits to replay from '{}'. " +
                        "Falling back to mirroring the remote head as a single revision.",
                        git.remoteUri(), e);
            return null;
        }
    }

    @Nullable
    private Revision commitUpstreamCommit(
            CommandExecutor executor, GitWithAuth git, UpstreamCommit upstreamCommit,
            MirrorDelta delta, String mirrorStatePath, Revision localRev,
            int maxNumFiles, long maxNumBytes) throws IOException {
        if (delta.numBytes > maxNumBytes || delta.upserts.size() > maxNumFiles) {
            // Without staging, the limits of a single commit are the limits of the whole changes.
            try {
                checkLimits(delta, stagingEnabled ? maxNumStagedFiles : maxNumFiles,
                            stagingEnabled ? maxNumStagedBytes : maxNumBytes);
            } catch (MirrorException e) {
                // The files staged before the limits were exceeded or staging was disabled are useless.
                removeStaleStaging(executor, localRev);
                throw e;
            }
            return stageAndPublish(executor, git, upstreamCommit, delta, mirrorStatePath, localRev,
                                   maxNumFiles, maxNumBytes);
        }

        // Removals must come first to handle a file replaced by a directory and vice versa.
        final Map<String, Change<?>> changes = new LinkedHashMap<>();
        delta.removals.forEach(path -> changes.put(path, Change.ofRemoval(path)));
        try (ObjectReader reader = git.getRepository().newObjectReader()) {
            for (Map.Entry<String, ObjectId> entry : delta.upserts.entrySet()) {
                changes.put(entry.getKey(), newUpsert(entry.getKey(), reader, entry.getValue()));
            }
        }
        changes.put(mirrorStatePath, newMirrorStateChange(upstreamCommit, mirrorStatePath, localRev));
        validateChanges(changes);
        if (localRepo().getOrNull(localRev, stagingStatePath()).join() != null) {
            // Left by a staged mirroring that was abandoned.
            changes.put(stagingDir, Change.ofRemoval(stagingDir));
        }

        logger.info(upstreamCommit.summary());
        return pushUpstreamCommit(executor, upstreamCommit, localRev, changes.values());
    }

    private void checkLimits(MirrorDelta delta, int maxNumFiles, long maxNumBytes) {
        if (delta.upserts.size() > maxNumFiles) {
            throw newMirrorException(maxNumFiles, "files");
        }
        if (delta.numBytes > maxNumBytes) {
            throw newMirrorException(maxNumBytes, "bytes");
        }
    }

    private Change<?> newMirrorStateChange(UpstreamCommit upstreamCommit, String mirrorStatePath,
                                           Revision localRev) {
        final String sourceRevision = upstreamCommit.id().name();
        final MirrorState newMirrorState = new MirrorState(sourceRevision, sourceRevision, localRev.text(),
                                                           MirrorDirection.REMOTE_TO_LOCAL, hashString());
        return Change.ofJsonUpsert(mirrorStatePath, Jackson.valueToTree(newMirrorState));
    }

    @Nullable
    private Revision pushUpstreamCommit(CommandExecutor executor, UpstreamCommit upstreamCommit,
                                        Revision baseRevision, Iterable<Change<?>> changes) {
        final String upstreamCommitId = upstreamCommitIdToPublish(upstreamCommit.id());
        try {
            return executor.execute(Command.push(
                    null, upstreamCommit.author(), localRepo().parent().name(), localRepo().name(),
                    baseRevision, upstreamCommit.summary(), upstreamCommit.detail(), Markup.PLAINTEXT,
                    upstreamCommitId, publishRemoteCommitTags() && upstreamCommitId != null,
                    changes)).join();
        } catch (CompletionException e) {
            // The cause may be wrapped again when the command is replicated via ZooKeeper.
            if (Exceptions.peel(e) instanceof RedundantChangeException) {
                return null;
            }
            throw e;
        }
    }

    private String stagingStatePath() {
        return stagingDir + "/state.json";
    }

    private String toStagingPath(String localPath) {
        return stagingDir + "/files" + localPath;
    }

    /**
     * Pushes the contents to the staging directory with multiple commits first, each of which does not exceed
     * the limits. Then a single commit moves them to the local path. Because a rename only carries the paths,
     * the size of the last commit does not depend on the size of the contents, and the files under the local
     * path are never exposed in a partially mirrored state.
     */
    private Revision stageAndPublish(
            CommandExecutor executor, GitWithAuth git, UpstreamCommit upstreamCommit, MirrorDelta delta,
            String mirrorStatePath, Revision localRev, int maxNumFiles, long maxNumBytes) throws IOException {
        final Map<String, Change<?>> removals = new LinkedHashMap<>();
        final List<String> errors = new ArrayList<>();
        delta.removals.forEach(path -> {
            final Change<?> removal = Change.ofRemoval(path);
            validateChange(removal, errors);
            removals.put(path, removal);
        });

        final String commitId = upstreamCommit.id().name();
        final JsonNode stagingState = Jackson.valueToTree(ImmutableMap.of("remoteRevision", commitId,
                                                                         "configHash", hashString()));
        Revision baseRevision = localRev;
        try (ObjectReader reader = git.getRepository().newObjectReader()) {
            // Fail before staging anything if there is a file that can never be pushed.
            for (Map.Entry<String, ObjectId> entry : delta.upserts.entrySet()) {
                if (reader.getObjectSize(entry.getValue(), ObjectReader.OBJ_ANY) > maxNumBytes) {
                    throw newMirrorException(maxNumBytes, "bytes in a single file: " + entry.getKey());
                }
                // Validate with the final path.
                validateChange(newUpsert(entry.getKey(), reader, entry.getValue()), errors);
            }
            throwIfInvalid(errors);

            final List<Change<?>> chunk = new ArrayList<>();
            final Map<String, ObjectId> remaining = new LinkedHashMap<>(delta.upserts);
            final Entry<?> oldStagingState = localRepo().getOrNull(localRev, stagingStatePath()).join();
            final Map<String, Entry<?>> staged =
                    localRepo().find(localRev, stagingDir + "/**", FIND_ALL_WITHOUT_CONTENT).join();
            if (oldStagingState != null && oldStagingState.type() == EntryType.JSON &&
                stagingState.equals(oldStagingState.content()) &&
                removeStagedFiles(reader, localRev, staged, remaining)) {
                logger.info("Resuming the staged mirroring of {}: {} of {} file(s) are staged already.",
                            commitId, delta.upserts.size() - remaining.size(), delta.upserts.size());
            } else {
                if (!staged.isEmpty()) {
                    // Staged for a different commit or configuration, or modified by someone else.
                    chunk.add(Change.ofRemoval(stagingDir));
                }
                chunk.add(Change.ofJsonUpsert(stagingStatePath(), stagingState));
            }

            int numFiles = 0;
            long numBytes = 0;
            for (Map.Entry<String, ObjectId> entry : remaining.entrySet()) {
                final long size = reader.getObjectSize(entry.getValue(), ObjectReader.OBJ_ANY);
                if (numFiles > 0 && (numFiles >= maxNumFiles || numBytes > maxNumBytes - size)) {
                    baseRevision = pushStaging(executor, commitId, baseRevision, chunk);
                    chunk.clear();
                    numFiles = 0;
                    numBytes = 0;
                }
                chunk.add(newUpsert(toStagingPath(entry.getKey()), reader, entry.getValue()));
                numFiles++;
                numBytes += size;
            }
            if (!chunk.isEmpty()) {
                baseRevision = pushStaging(executor, commitId, baseRevision, chunk);
            }
        }

        logger.info(upstreamCommit.summary());
        return retryOnUnrelatedCommit(baseRevision, rev -> {
            final List<Change<?>> changes = new ArrayList<>(removals.values());
            delta.replaced.forEach(path -> changes.add(Change.ofRemoval(path)));
            delta.upserts.keySet().forEach(path -> changes.add(Change.ofRename(toStagingPath(path), path)));
            changes.add(newMirrorStateChange(upstreamCommit, mirrorStatePath, rev));
            // Remove the staging state and the staged files that are not necessary anymore.
            changes.add(Change.ofRemoval(stagingDir));
            return pushUpstreamCommit(executor, upstreamCommit, rev, changes);
        });
    }

    /**
     * Removes the files staged already from {@code remaining}. Returns {@code false} without touching it if
     * there is a staged file that is not expected, because anyone who has a permission can modify them.
     */
    private boolean removeStagedFiles(ObjectReader reader, Revision localRev, Map<String, Entry<?>> staged,
                                      Map<String, ObjectId> remaining) throws IOException {
        final Set<String> unexpected = new HashSet<>();
        staged.forEach((path, entry) -> {
            if (entry.type() != EntryType.DIRECTORY && !path.equals(stagingStatePath())) {
                unexpected.add(path);
            }
        });
        final Set<String> stagedPaths = new HashSet<>();
        final FileComparator comparator = new FileComparator(
                reader, localRev, (path, objectId) -> unexpected.add(path));
        for (Map.Entry<String, ObjectId> entry : remaining.entrySet()) {
            final String stagingPath = toStagingPath(entry.getKey());
            if (unexpected.remove(stagingPath)) {
                stagedPaths.add(entry.getKey());
                comparator.add(stagingPath, entry.getValue());
            }
        }
        comparator.flush();
        if (!unexpected.isEmpty()) {
            return false;
        }
        remaining.keySet().removeAll(stagedPaths);
        return true;
    }

    private Revision pushStaging(CommandExecutor executor, String commitId, Revision baseRevision,
                                 List<Change<?>> changes) {
        return retryOnUnrelatedCommit(baseRevision, rev -> executor.execute(Command.push(
                MIRROR_AUTHOR, localRepo().parent().name(), localRepo().name(), rev,
                "Stage " + changes.size() + " change(s) of " + commitId + " for the mirror '" + id() + '\'',
                "", Markup.PLAINTEXT, changes)).join());
    }

    /**
     * Retries the push if someone else pushed a commit that affects neither the local path nor the staging
     * directory. Otherwise, fails so that the next run calculates the changes again.
     */
    private Revision retryOnUnrelatedCommit(Revision baseRevision, Function<Revision, Revision> push) {
        for (int i = 0;; i++) {
            try {
                return push.apply(baseRevision);
            } catch (CompletionException e) {
                if (!(Exceptions.peel(e) instanceof ChangeConflictException) || i == MAX_STAGING_RETRIES) {
                    throw e;
                }
                final Revision head = localRepo().normalizeNow(Revision.HEAD);
                if (head.equals(baseRevision) ||
                    localRepo().findLatestRevision(baseRevision, localPath() + "**," + stagingDir + "/**")
                               .join() != null) {
                    throw e;
                }
                baseRevision = head;
            }
        }
    }

    /**
     * Removes the files staged by a mirroring that was abandoned. A failure does not affect the result of the
     * current mirroring because the next one tries again.
     */
    private void removeStaleStaging(CommandExecutor executor, Revision localRev) {
        try {
            if (localRepo().getOrNull(localRev, stagingStatePath()).join() != null) {
                pushStaging(executor, "an abandoned mirroring", localRev,
                            ImmutableList.of(Change.ofRemoval(stagingDir)));
            }
        } catch (Exception e) {
            logger.warn("Failed to remove the staged files of the mirror '{}' from {}/{}",
                        id(), localRepo().parent().name(), localRepo().name(), e);
        }
    }

    @Nullable
    private String upstreamCommitIdToPublish(ObjectId commitId) {
        if (!preserveRemoteCommitHistory() || !publishRemoteCommitTags()) {
            return null;
        }
        return commitId.name();
    }

    private String commitSummary(RevCommit commit) {
        final String shortMessage = commit.getShortMessage();
        if (!shortMessage.isEmpty()) {
            return shortMessage;
        }
        // Git allows an empty commit message, which would leave the history with a blank row.
        return "Mirror " + commit.abbreviate(OBJECT_ID_ABBREV_STRING_LENGTH).name() + ", '" + remoteUri() +
               "' to the repository '" + localRepo().name() + '\'';
    }

    private static Author upstreamAuthor(RevCommit commit) {
        final PersonIdent ident = commit.getAuthorIdent();
        if (ident == null || ident.getName() == null || ident.getEmailAddress() == null) {
            return MIRROR_AUTHOR;
        }
        try {
            return new Author(ident.getName(), ident.getEmailAddress());
        } catch (RuntimeException e) {
            // Git accepts identities that Author does not, such as an empty e-mail address.
            logger.debug("Cannot use the remote commit author of {}: {}", commit.name(), ident, e);
            return MIRROR_AUTHOR;
        }
    }

    /**
     * Collects the changes required to make the local repository at {@code localRev} same with the remote
     * repository at {@code commitId}.
     *
     * @param previousCommitId the remote commit whose content is same with the local repository at
     *                         {@code localRev}, or {@code null} if unknown
     */
    private MirrorDelta collectChanges(
            GitWithAuth git, @Nullable ObjectId previousCommitId, ObjectId commitId, Revision localRev,
            String mirrorStatePath) throws IOException {
        if (previousCommitId != null) {
            try {
                return collectIncrementalChanges(git, previousCommitId, commitId, mirrorStatePath);
            } catch (MissingObjectException e) {
                // The fetch cache is shallow or has been removed.
                logger.info("Falling back to a full mirroring of '{}' because the objects of the previous " +
                            "commit {} are not available.", remoteUri(), previousCommitId.name());
                logger.debug("Missing object:", e);
            }
        }
        return collectAllChanges(git, commitId, localRev, mirrorStatePath);
    }

    /**
     * Collects the difference between the two remote commits. The subtrees whose object IDs are same are
     * not visited and the contents of the unchanged files are not read.
     */
    private MirrorDelta collectIncrementalChanges(
            GitWithAuth git, ObjectId previousCommitId, ObjectId commitId,
            String mirrorStatePath) throws IOException {
        final MirrorDelta delta = new MirrorDelta();
        try (ObjectReader reader = git.getRepository().newObjectReader();
             // Use NameConflictTreeWalk to handle a file replaced by a directory and vice versa.
             TreeWalk treeWalk = new NameConflictTreeWalk(reader);
             RevWalk revWalk = new RevWalk(reader)) {
            treeWalk.addTree(revWalk.parseTree(previousCommitId).getId());
            treeWalk.addTree(revWalk.parseTree(commitId).getId());
            treeWalk.setFilter(TreeFilter.ANY_DIFF);

            while (treeWalk.next()) {
                final String path = '/' + treeWalk.getPathString();
                final String oldLocalPath = toLocalPath(path, treeWalk.getFileMode(0));
                final String newLocalPath = toLocalPath(path, treeWalk.getFileMode(1));
                if (newLocalPath != null) {
                    if (!newLocalPath.equals(mirrorStatePath)) {
                        final ObjectId objectId = treeWalk.getObjectId(1);
                        // The IDs can be same if only the file mode is changed.
                        if (oldLocalPath == null || !objectId.equals(treeWalk.getObjectId(0))) {
                            delta.upsert(newLocalPath, reader, objectId, oldLocalPath != null);
                        }
                    }
                } else if (oldLocalPath != null && !oldLocalPath.equals(mirrorStatePath)) {
                    delta.removals.add(oldLocalPath);
                }

                if (shouldVisitTree(path, treeWalk.getFileMode(0)) ||
                    shouldVisitTree(path, treeWalk.getFileMode(1))) {
                    maybeEnterSubtree(treeWalk, remotePath(), path);
                }
            }
        }
        logger.debug("Collected incremental changes of '{}' between {} and {}: {} upsert(s), {} removal(s)",
                     remoteUri(), previousCommitId.name(), commitId.name(), delta.upserts.size(),
                     delta.removals.size());
        return delta;
    }

    /**
     * Collects the difference between the remote commit and the local repository by reading all files.
     */
    private MirrorDelta collectAllChanges(GitWithAuth git, ObjectId commitId, Revision localRev,
                                          String mirrorStatePath) throws IOException {
        final MirrorDelta delta = new MirrorDelta();
        localRepo().find(localRev, localPath() + "**", FIND_ALL_WITHOUT_CONTENT).join()
                   .forEach((path, entry) -> {
                       if (entry.type() != EntryType.DIRECTORY && !path.equals(mirrorStatePath) &&
                           !MirrorStaging.contains(path)) {
                           delta.removals.add(path);
                       }
                   });

        try (ObjectReader reader = git.getRepository().newObjectReader();
             TreeWalk treeWalk = new TreeWalk(reader);
             RevWalk revWalk = new RevWalk(reader)) {

            // Prepare to traverse the tree.
            treeWalk.addTree(revWalk.parseTree(commitId).getId());

            final FileComparator comparator = new FileComparator(
                    reader, localRev, (path, objectId) -> delta.upsert(path, reader, objectId, true));
            while (treeWalk.next()) {
                final FileMode fileMode = treeWalk.getFileMode();
                final String path = '/' + treeWalk.getPathString();
                if (shouldVisitTree(path, fileMode)) {
                    maybeEnterSubtree(treeWalk, remotePath(), path);
                    continue;
                }
                final String localPath = toLocalPath(path, fileMode);
                if (localPath == null || localPath.equals(mirrorStatePath)) {
                    continue;
                }
                final ObjectId objectId = treeWalk.getObjectId(0);
                if (delta.removals.remove(localPath)) {
                    comparator.add(localPath, objectId);
                } else {
                    delta.upsert(localPath, reader, objectId, false);
                }
            }
            comparator.flush();
        }
        logger.debug("Collected changes of '{}' at {} by comparing all files: {} upsert(s), {} removal(s)",
                     remoteUri(), commitId.name(), delta.upserts.size(), delta.removals.size());
        return delta;
    }

    private static Change<?> newUpsert(String path, ObjectReader reader, ObjectId objectId)
            throws IOException {
        final String content = new String(reader.open(objectId).getBytes(), UTF_8);
        final EntryType entryType = EntryType.guessFromPath(path);
        switch (entryType) {
            case JSON:
                return Change.ofJsonUpsert(path, content);
            case YAML:
                return Change.ofYamlUpsert(path, content);
            case TEXT:
                return Change.ofTextUpsert(path, content);
            default:
                throw new Error("unexpected entry type: " + entryType + " (path: " + path + ')');
        }
    }

    private boolean isIgnored(String path, FileMode fileMode) {
        return ignoreNode() != null && path.startsWith(remotePath()) &&
               ignoreNode().isIgnored('/' + path.substring(remotePath().length()),
                                      fileMode == FileMode.TREE) == MatchResult.IGNORED;
    }

    private boolean shouldVisitTree(String path, FileMode fileMode) {
        return fileMode == FileMode.TREE && !isIgnored(path, fileMode);
    }

    /**
     * Returns the local path of the specified remote entry, or {@code null} if it must not be mirrored.
     */
    @Nullable
    private String toLocalPath(String path, FileMode fileMode) {
        if (fileMode != FileMode.REGULAR_FILE && fileMode != FileMode.EXECUTABLE_FILE) {
            // Skip non-file entries.
            return null;
        }
        // Skip the entries that are not under the remote path.
        if (!path.startsWith(remotePath()) || isIgnored(path, fileMode)) {
            return null;
        }
        if (MirrorStaging.contains(path)) {
            // The remote may be a repository of Central Dogma, whose mirror is staging files.
            return null;
        }
        if (path.endsWith("/.gitmodules")) {
            // Submodules are not supported.
            return null;
        }
        final String localPath = localPath() + path.substring(remotePath().length());
        // Skip the entry whose path does not conform to CD's path rule.
        return Util.isValidFilePath(localPath) && !MirrorStaging.contains(localPath) ? localPath : null;
    }

    private MirrorResult newMirrorResultForUpToDate(Ref headBranchRef, Instant triggeredTime) {
        final String abbrId = headBranchRef.getObjectId().abbreviate(OBJECT_ID_ABBREV_STRING_LENGTH).name();
        final String message = String.format("Repository '%s/%s' already at %s, %s#%s",
                                             localRepo().parent().name(), localRepo().name(), abbrId,
                                             remoteRepoUri(), remoteBranch());
        // The local repository is up-to date.
        logger.debug(message);
        return newMirrorResult(MirrorStatus.UP_TO_DATE, message, triggeredTime);
    }

    @Nullable
    private MirrorState localCurrentMirrorState(String mirrorStatePath, Revision localRev)
            throws JsonParseException, JsonMappingException {
        final Entry<?> mirrorStateJson = localRepo().getOrNull(localRev, mirrorStatePath).join();
        if (mirrorStateJson == null || mirrorStateJson.type() != EntryType.JSON) {
            return null;
        } else {
            return Jackson.treeToValue((TreeNode) mirrorStateJson.content(), MirrorState.class);
        }
    }

    private Ref getHeadBranchRef(GitWithAuth git) throws GitAPIException {
        if (!remoteBranch().isEmpty()) {
            final String headBranchRefName = Constants.R_HEADS + remoteBranch();
            final Collection<Ref> refs = lsRemote(git, true);
            return findHeadBranchRef(git, headBranchRefName, refs);
        }

        // Otherwise, we need to figure out which branch we should fetch.
        // Fetch the remote reference list to determine the default branch.
        final Collection<Ref> refs = lsRemote(git, false);

        // Find and resolve 'HEAD' reference, which leads us to the default branch.
        final Optional<String> headRefNameOptional = refs.stream()
                                                         .filter(ref -> Constants.HEAD.equals(ref.getName()))
                                                         .map(ref -> ref.getTarget().getName())
                                                         .findFirst();
        final String headBranchRefName;
        if (headRefNameOptional.isPresent()) {
            headBranchRefName = headRefNameOptional.get();
        } else {
            // We should not reach here, but if we do, fall back to 'refs/heads/master'.
            headBranchRefName = HEAD_REF_MASTER;
        }
        return findHeadBranchRef(git, headBranchRefName, refs);
    }

    private static Collection<Ref> lsRemote(GitWithAuth git,
                                            boolean setHeads) throws GitAPIException {
        return git.lsRemote()
                  .setTags(false)
                  .setTimeout(GIT_TIMEOUT_SECS)
                  .setHeads(setHeads)
                  .call();
    }

    private static Ref findHeadBranchRef(GitWithAuth git, String headBranchRefName, Collection<Ref> refs) {
        final Optional<Ref> headBranchRef = refs.stream()
                                                .filter(ref -> headBranchRefName.equals(ref.getName()))
                                                .findFirst();
        if (headBranchRef.isPresent()) {
            return headBranchRef.get();
        }
        throw new GitMirrorException("Remote does not have " + headBranchRefName + " branch. remote: " +
                                     git.remoteUri());
    }

    private static String generateCommitDetail(RevCommit headCommit) {
        final PersonIdent authorIdent = headCommit.getAuthorIdent();
        return "Remote commit:\n" +
               "- SHA: " + headCommit.name() + '\n' +
               "- Subject: " + headCommit.getShortMessage() + '\n' +
               "- Author: " + authorIdent.getName() + " <" +
               authorIdent.getEmailAddress() + "> \n" +
               "- Date: " + authorIdent.getWhen() + "\n\n" +
               headCommit.getFullMessage();
    }

    @Nullable
    private MirrorState remoteCurrentMirrorState(
            ObjectReader reader, TreeWalk treeWalk, String mirrorStatePath) {
        try {
            while (treeWalk.next()) {
                final FileMode fileMode = treeWalk.getFileMode();
                final String path = '/' + treeWalk.getPathString();

                // Recurse into a directory if necessary.
                if (fileMode == FileMode.TREE) {
                    if (remotePath().startsWith(path + '/')) {
                        treeWalk.enterSubtree();
                    }
                    continue;
                }

                if (!path.equals(mirrorStatePath)) {
                    continue;
                }

                final byte[] content = currentEntryContent(reader, treeWalk);
                return Jackson.readValue(content, MirrorState.class);
            }
            // There's no mirror state file which means this is the first mirroring or the file is removed.
            return null;
        } catch (Exception e) {
            logger.warn("Unexpected exception while retrieving the remote source revision", e);
            return null;
        }
    }

    /**
     * Returns the fetch depth for the next remote fetch.
     *
     * <p>A depth of {@code 0} means no fetch depth limit because {@code fetchRemoteHead()} calls
     * {@link FetchCommand#setDepth(int)} only for positive values.
     */
    static int fetchDepth(boolean preserveRemoteCommitHistory,
                          org.eclipse.jgit.lib.Repository repository, String headBranchRefName,
                          @Nullable MirrorState oldMirrorState) throws IOException {
        if (!preserveRemoteCommitHistory) {
            return 2;
        }
        if (oldMirrorState == null || oldMirrorState.remoteRevision() == null) {
            return INITIAL_FETCH_DEPTH;
        }

        try {
            final ObjectId previousCommitId = ObjectId.fromString(oldMirrorState.remoteRevision());
            final Ref cachedHead = repository.exactRef(headBranchRefName);
            if (cachedHead == null || cachedHead.getObjectId() == null ||
                !repository.getObjectDatabase().has(previousCommitId)) {
                return INITIAL_FETCH_DEPTH;
            }
            if (previousCommitId.equals(cachedHead.getObjectId())) {
                return 0;
            }

            try (RevWalk revWalk = new RevWalk(repository)) {
                final RevCommit previousCommit = revWalk.parseCommit(previousCommitId);
                final RevCommit cachedHeadCommit = revWalk.parseCommit(cachedHead.getObjectId());
                return revWalk.isMergedInto(previousCommit, cachedHeadCommit) ? 0 : INITIAL_FETCH_DEPTH;
            } catch (IOException e) {
                logger.debug("Failed to validate the Git mirror fetch cache", e);
                return INITIAL_FETCH_DEPTH;
            }
        } catch (IllegalArgumentException ignored) {
            return INITIAL_FETCH_DEPTH;
        }
    }

    private static ObjectId fetchRemoteHeadAndGetCommitId(
            GitWithAuth git, String headBranchRefName, int depth) throws GitAPIException, IOException {
        final FetchResult fetchResult = fetchRemoteHeadWithRetry(git, headBranchRefName, depth);
        final ObjectId commitId = fetchResult.getAdvertisedRef(headBranchRefName).getObjectId();
        final RefUpdate refUpdate = git.getRepository().updateRef(headBranchRefName);
        refUpdate.setNewObjectId(commitId);
        refUpdate.setForceUpdate(true);
        refUpdate.update();
        return commitId;
    }

    static FetchResult fetchRemoteHeadWithRetry(
            GitWithAuth git, String headBranchRefName, int depth) throws GitAPIException, IOException {
        final org.eclipse.jgit.lib.Repository repository = git.getRepository();
        try {
            return fetchRemoteHead(git, headBranchRefName, depth);
        } catch (TransportException firstFailure) {
            if (!hasShallowNegotiationFailure(firstFailure)) {
                invalidateFetchCache(repository, firstFailure);
                throw firstFailure;
            }
            // JGit can fail to negotiate a force-push from an existing shallow fetch cache.
            try {
                resetShallowFetchCache(repository);
            } catch (IOException resetFailure) {
                resetFailure.addSuppressed(firstFailure);
                throw resetFailure;
            }
            try {
                return fetchRemoteHead(
                        git, headBranchRefName, depth == 0 ? INITIAL_FETCH_DEPTH : depth);
            } catch (GitAPIException | RuntimeException retryFailure) {
                invalidateFetchCache(repository, retryFailure);
                retryFailure.addSuppressed(firstFailure);
                throw retryFailure;
            }
        } catch (GitAPIException | RuntimeException firstFailure) {
            invalidateFetchCache(repository, firstFailure);
            throw firstFailure;
        }
    }

    private static FetchResult fetchRemoteHead(GitWithAuth git, String headBranchRefName, int depth)
            throws GitAPIException {
        final FetchCommand fetch = git.fetch()
                                      .setRefSpecs(new RefSpec(headBranchRefName))
                                      .setRemoveDeletedRefs(true)
                                      .setTagOpt(TagOpt.NO_TAGS)
                                      .setTimeout(GIT_TIMEOUT_SECS);
        if (depth > 0) {
            fetch.setDepth(depth);
        }
        return fetch.call();
    }

    private static boolean hasShallowNegotiationFailure(Throwable cause) {
        while (cause != null) {
            if (cause instanceof PackProtocolException && cause.getMessage() != null &&
                cause.getMessage().startsWith("Expected ACK/NAK")) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static void invalidateFetchCache(
            org.eclipse.jgit.lib.Repository repository, Throwable failure) {
        try {
            resetShallowFetchCache(repository);
        } catch (IOException resetFailure) {
            failure.addSuppressed(resetFailure);
        }
    }

    private static void resetShallowFetchCache(
            org.eclipse.jgit.lib.Repository repository) throws IOException {
        for (Ref head : repository.getRefDatabase().getRefsByPrefix(Constants.R_HEADS)) {
            final RefUpdate delete = repository.updateRef(head.getName());
            delete.setExpectedOldObjectId(head.getObjectId());
            delete.setForceUpdate(true);
            final Result result = delete.delete();
            if (result != Result.FORCED && result != Result.NO_CHANGE) {
                throw new IOException("failed to reset shallow fetch ref " + head.getName() +
                                      ": " + result);
            }
        }
        repository.getObjectDatabase().setShallowCommits(ImmutableSet.of());
    }

    private Map<String, Entry<?>> localHeadEntries(Revision localHead) {
        final Map<String, Entry<?>> localRawHeadEntries = localRepo().find(localHead, localPath() + "**")
                                                                     .join();
        return filterByGitignore(localRawHeadEntries, localPath());
    }

    private boolean addModifiedEntryToCache(Revision localHead, DirCache dirCache, ObjectReader reader,
                                            ObjectInserter inserter, TreeWalk treeWalk,
                                            int maxNumFiles, long maxNumBytes) throws IOException {
        final Map<String, Entry<?>> localHeadEntries = localHeadEntries(localHead);
        long numFiles = 0;
        long numBytes = 0;
        boolean hasChanges = false;
        while (treeWalk.next()) {
            final FileMode fileMode = treeWalk.getFileMode();
            final String pathString = treeWalk.getPathString();
            final String remoteFilePath = '/' + pathString;

            // Recurse into a directory if necessary.
            if (fileMode == FileMode.TREE) {
                maybeEnterSubtree(treeWalk, remotePath(), remoteFilePath);
                continue;
            }

            if (fileMode != FileMode.REGULAR_FILE && fileMode != FileMode.EXECUTABLE_FILE) {
                // Skip non-file entries.
                continue;
            }

            // Skip the entries that are not under the remote path.
            if (!remoteFilePath.startsWith(remotePath())) {
                continue;
            }

            final String localFilePath = localPath() + remoteFilePath.substring(remotePath().length());

            // Skip the entry whose path does not conform to CD's path rule.
            if (!Util.isValidFilePath(localFilePath)) {
                continue;
            }
            if (localFilePath.endsWith(MIRROR_STATE_FILE_NAME)) {
                // Skip the mirror state file as it only exists in the remote repository.
                continue;
            }

            final Entry<?> entry = localHeadEntries.remove(localFilePath);
            if (entry == null) {
                // Remove a deleted entry.
                hasChanges = true;
                applyPathEdit(dirCache, new DeletePath(pathString));
                continue;
            }

            if (++numFiles > maxNumFiles) {
                throw newMirrorException(maxNumFiles, "files");
            }

            final byte[] oldContent = currentEntryContent(reader, treeWalk);
            final long contentLength = applyPathEdit(dirCache, inserter, pathString, entry, oldContent);
            if (contentLength > 0) {
                hasChanges = true;
            }
            numBytes += contentLength;
            if (numBytes > maxNumBytes) {
                throw newMirrorException(maxNumBytes, "bytes");
            }
        }

        // Add newly added entries.
        for (Map.Entry<String, Entry<?>> entry : localHeadEntries.entrySet()) {
            final Entry<?> value = entry.getValue();
            if (value.type() == EntryType.DIRECTORY) {
                continue;
            }
            if (entry.getKey().endsWith(MIRROR_STATE_FILE_NAME)) {
                continue;
            }

            if (++numFiles > maxNumFiles) {
                throw newMirrorException(maxNumFiles, "files");
            }

            final String convertedPath = remotePath().substring(1) + // Strip the leading '/'
                                         entry.getKey().substring(localPath().length());
            final long contentLength = applyPathEdit(dirCache, inserter, convertedPath, value, null);
            if (contentLength > 0) {
                hasChanges = true;
            }
            numBytes += contentLength;
            if (numBytes > maxNumBytes) {
                throw newMirrorException(maxNumBytes, "bytes");
            }
        }
        return hasChanges;
    }

    private static long applyPathEdit(DirCache dirCache, ObjectInserter inserter, String pathString,
                                      Entry<?> entry, byte @Nullable [] oldContent)
            throws JsonProcessingException {
        switch (EntryType.guessFromPath(pathString)) {
            case JSON:
            case YAML:
                final String oldData = oldContent != null ? sanitizeText(new String(oldContent, UTF_8)) : null;
                final String newData = sanitizeText(entry.rawContent());
                assert newData != null;
                // Upsert only when the contents are really different.
                if (!newData.equals(oldData)) {
                    applyPathEdit(dirCache, new InsertText(pathString, inserter, newData));
                    return newData.length();
                }
                break;
            case TEXT:
                final String sanitizedOldText = oldContent != null ?
                                                sanitizeText(new String(oldContent, UTF_8)) : null;
                final String sanitizedNewText = entry.contentAsText(); // Already sanitized when committing.
                // Upsert only when the contents are really different.
                if (!sanitizedNewText.equals(sanitizedOldText)) {
                    applyPathEdit(dirCache, new InsertText(pathString, inserter, sanitizedNewText));
                    return sanitizedNewText.length();
                }
                break;
        }
        return 0;
    }

    private static void applyPathEdit(DirCache dirCache, PathEdit edit) {
        final DirCacheEditor e = dirCache.editor();
        e.add(edit);
        e.finish();
    }

    private static byte[] currentEntryContent(ObjectReader reader, TreeWalk treeWalk) throws IOException {
        final ObjectId objectId = treeWalk.getObjectId(0);
        return reader.open(objectId).getBytes();
    }

    private static void maybeEnterSubtree(
            TreeWalk treeWalk, String remotePath, String path) throws IOException {
        // Enter if the directory is under the remote path.
        // e.g.
        // path == /foo/bar
        // remotePath == /foo/
        if (path.startsWith(remotePath)) {
            treeWalk.enterSubtree();
            return;
        }

        // Enter if the directory is equal to the remote path.
        // e.g.
        // path == /foo
        // remotePath == /foo/
        final int pathLen = path.length() + 1; // Include the trailing '/'.
        if (pathLen == remotePath.length() && remotePath.startsWith(path)) {
            treeWalk.enterSubtree();
            return;
        }

        // Enter if the directory is the parent of the remote path.
        // e.g.
        // path == /foo
        // remotePath == /foo/bar/
        if (pathLen < remotePath.length() && remotePath.startsWith(path + '/')) {
            treeWalk.enterSubtree();
        }
    }

    /**
     * Removes {@code \r} and appends {@code \n} on the last line if it does not end with {@code \n}.
     */
    private static String sanitizeText(String text) {
        if (text.indexOf('\r') >= 0) {
            text = CR.matcher(text).replaceAll("");
        }
        if (!text.isEmpty() && !text.endsWith("\n")) {
            text += "\n";
        }
        return text;
    }

    private static ObjectId commit(org.eclipse.jgit.lib.Repository gitRepository, DirCache dirCache,
                                   ObjectId headCommitId, String message) throws IOException {
        try (ObjectInserter inserter = gitRepository.newObjectInserter()) {
            // flush the current index to repository and get the result tree object id.
            final ObjectId nextTreeId = dirCache.writeTree(inserter);
            // build a commit object
            final PersonIdent personIdent =
                    new PersonIdent(MIRROR_AUTHOR.name(), MIRROR_AUTHOR.email(),
                                    System.currentTimeMillis() / 1000L * 1000L, // Drop the milliseconds
                                    0);

            final CommitBuilder commitBuilder = new CommitBuilder();
            commitBuilder.setAuthor(personIdent);
            commitBuilder.setCommitter(personIdent);
            commitBuilder.setTreeId(nextTreeId);
            commitBuilder.setEncoding(UTF_8);
            commitBuilder.setParentId(headCommitId);
            commitBuilder.setMessage(message);

            final ObjectId nextCommitId = inserter.insert(commitBuilder);
            inserter.flush();
            return nextCommitId;
        }
    }

    private MirrorException newMirrorException(long number, String filesOrBytes) {
        return new MirrorException("mirror (" + remoteRepoUri() + '#' + remoteBranch() +
                                   ") contains more than " + number + ' ' + filesOrBytes);
    }

    static void updateRef(org.eclipse.jgit.lib.Repository jGitRepository, RevWalk revWalk,
                          String ref, ObjectId commitId) throws IOException {
        final RefUpdate refUpdate = jGitRepository.updateRef(ref);
        refUpdate.setNewObjectId(commitId);

        final Result res = refUpdate.update(revWalk);
        switch (res) {
            case NEW:
            case FAST_FORWARD:
                // Expected
                break;
            default:
                throw new StorageException("unexpected refUpdate state: " + res);
        }
    }

    private final class UpstreamCommitPlan {
        private final GitWithAuth git;
        private final ImmutableList<UpstreamCommit> commits;
        private final boolean snapshot;

        UpstreamCommitPlan(GitWithAuth git, ImmutableList<UpstreamCommit> commits, boolean snapshot) {
            this.git = git;
            this.commits = commits;
            this.snapshot = snapshot;
        }

        List<UpstreamCommit> commits() {
            return commits;
        }

        boolean snapshot() {
            return snapshot;
        }

        CommittedUpstreamCommits applyUpstreamCommits(
                CommandExecutor executor, String mirrorStatePath, Revision localRev,
                @Nullable ObjectId previousCommitId, int maxNumFiles, long maxNumBytes) throws IOException {
            Revision revision = null;
            int committed = 0;
            for (UpstreamCommit upstreamCommit : commits) {
                final MirrorDelta delta =
                        collectChanges(git, previousCommitId, upstreamCommit.id(), localRev,
                                       mirrorStatePath);
                final Revision committedRevision =
                        commitUpstreamCommit(executor, git, upstreamCommit, delta, mirrorStatePath, localRev,
                                             maxNumFiles, maxNumBytes);
                // The local repository has the content of this commit from now on.
                previousCommitId = upstreamCommit.id();
                if (committedRevision == null) {
                    continue;
                }
                localRev = committedRevision;
                revision = committedRevision;
                committed++;
            }
            return new CommittedUpstreamCommits(revision, committed);
        }
    }

    /**
     * The paths of the changed files. The contents are not loaded until they are pushed.
     */
    private static final class MirrorDelta {
        private final Set<String> removals = new LinkedHashSet<>();
        private final Map<String, ObjectId> upserts = new LinkedHashMap<>();
        // The subset of the upserts that exist in the local repository.
        private final Set<String> replaced = new LinkedHashSet<>();
        private long numBytes;

        void upsert(String localPath, ObjectReader reader, ObjectId objectId, boolean exists)
                throws IOException {
            upserts.put(localPath, objectId);
            if (exists) {
                replaced.add(localPath);
            }
            numBytes += reader.getObjectSize(objectId, ObjectReader.OBJ_ANY);
        }
    }

    @FunctionalInterface
    private interface DifferentFileConsumer {
        void accept(String path, ObjectId objectId) throws IOException;
    }

    /**
     * Compares the files in the local repository with the Git objects while bounding the memory usage.
     */
    private final class FileComparator {
        private final ObjectReader reader;
        private final Revision localRev;
        private final DifferentFileConsumer consumer;
        private final Map<String, ObjectId> batch = new LinkedHashMap<>();
        private long batchBytes;

        FileComparator(ObjectReader reader, Revision localRev, DifferentFileConsumer consumer) {
            this.reader = reader;
            this.localRev = localRev;
            this.consumer = consumer;
        }

        void add(String path, ObjectId objectId) throws IOException {
            batch.put(path, objectId);
            batchBytes += reader.getObjectSize(objectId, ObjectReader.OBJ_ANY);
            if (batch.size() >= COMPARE_BATCH_FILES || batchBytes >= COMPARE_BATCH_BYTES) {
                flush();
            }
        }

        void flush() throws IOException {
            if (batch.isEmpty()) {
                return;
            }
            final Map<String, Entry<?>> entries =
                    localRepo().find(localRev, String.join(",", batch.keySet()), FIND_ALL_WITH_CONTENT)
                               .join();
            for (Map.Entry<String, ObjectId> entry : batch.entrySet()) {
                final Entry<?> oldEntry = entries.get(entry.getKey());
                if (oldEntry == null || !hasSameContent(oldEntry, entry.getValue())) {
                    consumer.accept(entry.getKey(), entry.getValue());
                }
            }
            batch.clear();
            batchBytes = 0;
        }

        private boolean hasSameContent(Entry<?> oldEntry, ObjectId objectId) throws IOException {
            final String oldContent = oldEntry.rawContent();
            // Do not load a file that is too large to be same. A character takes up to 3 bytes in UTF-8, or
            // 4 bytes for a surrogate pair, and a line may have an additional '\r' that is not stored.
            if (oldContent == null ||
                reader.getObjectSize(objectId, ObjectReader.OBJ_ANY) / 4 > oldContent.length()) {
                return false;
            }
            final String newContent = new String(reader.open(objectId).getBytes(), UTF_8);
            return sanitizeText(newContent).equals(oldContent);
        }
    }

    private static final class CommittedUpstreamCommits {
        @Nullable
        private final Revision lastRevision;
        private final int count;

        CommittedUpstreamCommits(@Nullable Revision lastRevision, int count) {
            this.lastRevision = lastRevision;
            this.count = count;
        }

        @Nullable
        Revision lastRevision() {
            return lastRevision;
        }

        int count() {
            return count;
        }
    }

    private static final class UpstreamCommit {
        private final ObjectId id;
        private final Author author;
        private final String summary;
        private final String detail;

        UpstreamCommit(ObjectId id, Author author, String summary, String detail) {
            this.id = id;
            this.author = author;
            this.summary = summary;
            this.detail = detail;
        }

        ObjectId id() {
            return id;
        }

        Author author() {
            return author;
        }

        String summary() {
            return summary;
        }

        String detail() {
            return detail;
        }
    }

    private static final class InsertText extends PathEdit {
        private final ObjectInserter inserter;
        private final String text;

        InsertText(String entryPath, ObjectInserter inserter, String text) {
            super(entryPath);
            this.inserter = inserter;
            this.text = text;
        }

        @Override
        public void apply(DirCacheEntry ent) {
            try {
                ent.setObjectId(inserter.insert(Constants.OBJ_BLOB, text.getBytes(UTF_8)));
                ent.setFileMode(FileMode.REGULAR_FILE);
            } catch (IOException e) {
                throw new StorageException("failed to create a new text blob", e);
            }
        }
    }
}
