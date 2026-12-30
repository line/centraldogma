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

import static com.linecorp.centraldogma.server.internal.mirror.MirroringTestUtils.EVERY_MINUTE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.eclipse.jgit.lib.ConfigConstants.CONFIG_COMMIT_SECTION;
import static org.eclipse.jgit.lib.ConfigConstants.CONFIG_KEY_GPGSIGN;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.spotify.futures.CompletableFutures;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.ChangeConflictException;
import com.linecorp.centraldogma.common.EntryType;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.server.command.AbstractPushCommand;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.command.CommandExecutorStatusManager;
import com.linecorp.centraldogma.server.command.ExecutionContext;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.mirror.MirrorContext;
import com.linecorp.centraldogma.server.mirror.MirrorDirection;
import com.linecorp.centraldogma.server.mirror.MirrorResult;
import com.linecorp.centraldogma.server.mirror.MirrorStatus;
import com.linecorp.centraldogma.server.storage.project.Project;
import com.linecorp.centraldogma.server.storage.repository.Repository;
import com.linecorp.centraldogma.testing.internal.ProjectManagerExtension;
import com.linecorp.centraldogma.testing.internal.TemporaryFolderExtension;
import com.linecorp.centraldogma.testing.internal.TestUtil;

class RemoteToLocalMirrorFetchTest {

    private static final int MAX_NUM_FILES = 32;
    private static final long MAX_NUM_BYTES = 1048576; // 1 MiB

    private static final String REPO_FOO = "foo";

    @RegisterExtension
    static final ProjectManagerExtension pmExtension = new ProjectManagerExtension() {
        private final ExecutorService worker = Executors.newFixedThreadPool(1);

        @Override
        protected Executor newWorker() {
            return worker;
        }

        @Override
        public void after(ExtensionContext context) throws Exception {
            try {
                super.after(context);
            } finally {
                worker.shutdownNow();
            }
        }
    };

    @RegisterExtension
    final TemporaryFolderExtension tempDir = new TemporaryFolderExtension() {
        @Override
        protected boolean runForEachTest() {
            return true;
        }
    };

    private final List<String> transportCommands = new ArrayList<>();

    private File workDir;
    private File gitWorkTree;
    private Git remoteGit;
    private String gitUri;
    private String projectName;
    private Repository localRepo;

    @BeforeEach
    void setUp(TestInfo testInfo) throws Exception {
        projectName = TestUtil.normalizedDisplayName(testInfo);
        workDir = new File(tempDir.getRoot().toFile(), "work-dir");
        gitWorkTree = new File(tempDir.getRoot().toFile(), "remote").getAbsoluteFile();
        final org.eclipse.jgit.lib.Repository gitRepo =
                new FileRepositoryBuilder().setWorkTree(gitWorkTree).build();
        gitRepo.create();
        final StoredConfig config = gitRepo.getConfig();
        config.setBoolean(CONFIG_COMMIT_SECTION, null, CONFIG_KEY_GPGSIGN, false);
        config.save();
        remoteGit = Git.wrap(gitRepo);
        remoteGit.commit().setMessage("Initial commit").call();

        final String gitDirPath = gitWorkTree.getPath().replace(File.separatorChar, '/') + "/.git";
        gitUri = "git+file://" + (gitDirPath.startsWith("/") ? "" : "/") + gitDirPath;

        final Project project = pmExtension.projectManager().create(projectName, Author.SYSTEM);
        localRepo = project.repos().create(REPO_FOO, Author.SYSTEM);
    }

    @Test
    void upToDateMirrorDoesNotFetchObjects() throws Exception {
        final DefaultGitMirror mirror = newMirror("/");
        commitToRemote("first.txt", "1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(transportCommands).containsExactly("LsRemoteCommand", "FetchCommand");

        // The remote head has not moved, so the mirror decides to skip with the advertised refs alone.
        transportCommands.clear();
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
        assertThat(transportCommands).containsExactly("LsRemoteCommand");

        // A new remote commit is fetched again.
        commitToRemote("second.txt", "2");
        transportCommands.clear();
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(transportCommands).containsExactly("LsRemoteCommand", "FetchCommand");
    }

    @Test
    void localChangeOutsideMirroredPathDoesNotFetchObjects() throws Exception {
        final DefaultGitMirror mirror = newMirror("/sub");
        commitToRemote("first.txt", "1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);

        // A local commit outside the mirrored path moves the local head while the remote head stays.
        // The mirrored files are intact, so there is nothing to compare.
        pmExtension.executor().execute(
                Command.push(Author.SYSTEM, projectName, REPO_FOO, Revision.HEAD, "Local change", "",
                             Markup.PLAINTEXT, Change.ofTextUpsert("/outside.txt", "x"))).join();

        transportCommands.clear();
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
        assertThat(transportCommands).containsExactly("LsRemoteCommand");
    }

    @Test
    void replayedCommitsUseTheRevisionTheyReadAsTheirBase() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final List<Revision> baseRevisions = new ArrayList<>();
        final CommandExecutor executor = new CapturingCommandExecutor(pmExtension.executor(), baseRevisions);

        assertThat(mirrorRemoteToLocal(mirror, executor).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(baseRevisions).containsExactly(baseline, baseline.forward(1));
    }

    @CsvSource({ "49, 49", "50, 1", "51, 1" })
    @ParameterizedTest
    void missingFetchCacheUsesABoundedFetch(int numNewCommits, int expectedRevisions) throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        for (int i = 0; i < 51; i++) {
            commitToRemote("initial.txt", Integer.toString(i));
        }
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        for (int i = 0; i < numNewCommits; i++) {
            commitToRemote("subsequent.txt", Integer.toString(i));
        }
        workDir = new File(tempDir.getRoot().toFile(), "empty-work-dir");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(expectedRevisions));
        assertThat(localContent("/subsequent.txt")).isEqualTo(Integer.toString(numNewCommits - 1));
    }

    @Test
    void interruptedReplayResumesFromTheLastCommittedUpstreamCommit() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        for (int i = 0; i < 150; i++) {
            commitToRemote("counter.txt", Integer.toString(i));
        }
        final CommandExecutor failingExecutor =
                new FailingCommandExecutor(pmExtension.executor(), 25);
        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror, failingExecutor))
                .hasRootCauseMessage("expected replay failure");
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(25));

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(150));
        assertThat(localContent("/counter.txt")).isEqualTo("149");
    }

    @Test
    void replayFailsAfterInterveningLocalCommitAndResumes() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final List<Revision> baseRevisions = new ArrayList<>();
        final CommandExecutor executor =
                new InterveningCommitExecutor(
                        pmExtension.executor(), baseRevisions,
                        Change.ofTextUpsert("/outside.txt", "local"));

        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror, executor))
                .hasRootCauseInstanceOf(ChangeConflictException.class);
        assertThat(baseRevisions).containsExactly(baseline, baseline.forward(1));
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localContent("/first.txt")).isEqualTo("1");
        assertThat(localContent("/outside.txt")).isEqualTo("local");
        assertThat(localRepo.find(Revision.HEAD, "/second.txt").join()).isEmpty();

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
        assertThat(localContent("/second.txt")).isEqualTo("2");
        assertThat(localRepo.find(Revision.HEAD, "/outside.txt").join()).isEmpty();
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void overlappingReplayDoesNotMoveMirrorStateBackwards() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("counter.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);
        commitToRemote("counter.txt", "1");
        commitToRemote("counter.txt", "2");

        final CompletableFuture<Void> firstCommit = new CompletableFuture<>();
        final CompletableFuture<Void> resume = new CompletableFuture<>();
        final CommandExecutor executor = new CapturingCommandExecutor(
                pmExtension.executor(), new ArrayList<>()) {
            private boolean paused;

            @Override
            public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
                final CompletableFuture<T> result = super.execute(ctx, command);
                if (paused || !(command instanceof AbstractPushCommand)) {
                    return result;
                }
                paused = true;
                return result.thenCompose(value -> {
                    firstCommit.complete(null);
                    return resume.thenApply(unused -> value);
                });
            }
        };
        final DefaultGitMirror secondMirror = newMirror("/", true);
        final File secondCache = new File(tempDir.getRoot().toFile(), "second-cache");
        final URIish remoteUri = new URIish(gitUri.substring("git+".length()));
        // Open both caches on this thread because distinct paths can share a striped lock.
        try (GitWithAuth firstGit = mirror.openGit(workDir, remoteUri, command -> {});
             GitWithAuth secondGit = secondMirror.openGit(secondCache, remoteUri, command -> {})) {
            final CompletableFuture<MirrorResult> firstRun = CompletableFuture.supplyAsync(() -> {
                try {
                    return mirror.mirrorRemoteToLocal(firstGit, executor, MAX_NUM_FILES, MAX_NUM_BYTES,
                                                      Instant.now());
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            try {
                firstCommit.get(10, TimeUnit.SECONDS);
                commitToRemote("counter.txt", "3");
                assertThat(secondMirror.mirrorRemoteToLocal(secondGit, pmExtension.executor(),
                                                           MAX_NUM_FILES, MAX_NUM_BYTES, Instant.now())
                                       .mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
            } finally {
                resume.complete(null);
                firstRun.handle((unused, cause) -> cause).get(10, TimeUnit.SECONDS);
            }

            assertThat(localContent("/counter.txt")).isEqualTo("3");
            assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
            assertThatThrownBy(firstRun::join).hasRootCauseInstanceOf(ChangeConflictException.class);
        }
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void replayFailsAfterInterveningDeletionAndRestoresItOnNextRun() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final List<Revision> baseRevisions = new ArrayList<>();
        final CommandExecutor executor =
                new InterveningCommitExecutor(
                        pmExtension.executor(), baseRevisions, Change.ofRemoval("/initial.txt"));

        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror, executor))
                .hasRootCauseInstanceOf(ChangeConflictException.class);
        assertThat(baseRevisions).containsExactly(baseline, baseline.forward(1));
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localRepo.find(Revision.HEAD, "/initial.txt").join()).isEmpty();
        assertThat(localRepo.find(Revision.HEAD, "/second.txt").join()).isEmpty();

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
        assertThat(localContent("/initial.txt")).isEqualTo("0");
        assertThat(localContent("/second.txt")).isEqualTo("2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void replayPreservesInterveningDeletionOutsideMirroredPath() throws Exception {
        pmExtension.executor().execute(
                Command.push(Author.SYSTEM, projectName, REPO_FOO, Revision.HEAD,
                             "Add outside file", "", Markup.PLAINTEXT,
                             Change.ofTextUpsert("/outside.txt", "local"))).join();
        final DefaultGitMirror mirror = newMirror("/target", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final CommandExecutor executor =
                new InterveningCommitExecutor(
                        pmExtension.executor(), new ArrayList<>(), Change.ofRemoval("/outside.txt"));

        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror, executor))
                .hasRootCauseInstanceOf(ChangeConflictException.class);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localRepo.find(Revision.HEAD, "/target/second.txt").join()).isEmpty();
        assertThat(localRepo.find(Revision.HEAD, "/outside.txt").join()).isEmpty();

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
        assertThat(localRepo.find(Revision.HEAD, "/outside.txt").join()).isEmpty();
        assertThat(localContent("/target/initial.txt")).isEqualTo("0");
        assertThat(localContent("/target/second.txt")).isEqualTo("2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void replayPreservesInterveningAdditionOutsideMirroredPath() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target", true);
        commitToRemote("initial.txt", "0");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final CommandExecutor executor =
                new InterveningCommitExecutor(
                        pmExtension.executor(), new ArrayList<>(),
                        Change.ofTextUpsert("/outside.txt", "local"));

        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror, executor))
                .hasRootCauseInstanceOf(ChangeConflictException.class);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localContent("/outside.txt")).isEqualTo("local");
        assertThat(localRepo.find(Revision.HEAD, "/target/second.txt").join()).isEmpty();

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
        assertThat(localContent("/outside.txt")).isEqualTo("local");
        assertThat(localContent("/target/initial.txt")).isEqualTo("0");
        assertThat(localContent("/target/second.txt")).isEqualTo("2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void replaysUpstreamFileDeletion() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("deleted.txt", "remove me");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        removeFromRemote("deleted.txt");
        commitToRemote("remaining.txt", "keep me");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localRepo.find(Revision.HEAD, "/deleted.txt").join()).isEmpty();
        assertThat(localContent("/remaining.txt")).isEqualTo("keep me");
    }

    @ValueSource(booleans = { false, true })
    @ParameterizedTest
    void mirrorsDirectoryAndFileTransitions(boolean preserveRemoteCommitHistory) throws Exception {
        final DefaultGitMirror mirror = newMirror("/", preserveRemoteCommitHistory);
        commitToRemote("dir/child.txt", "before");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localContent("/dir/child.txt")).isEqualTo("before");

        remoteGit.rm().addFilepattern("dir/child.txt").call();
        Files.deleteIfExists(gitWorkTree.toPath().resolve("dir"));
        commitToRemote("dir", "file");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localContent("/dir")).isEqualTo("file");
        assertThat(localRepo.find(Revision.HEAD, "/dir/child.txt").join()).isEmpty();

        remoteGit.rm().addFilepattern("dir").call();
        commitToRemote("dir/child.txt", "after");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localContent("/dir/child.txt")).isEqualTo("after");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void replaysIntermediateDirectoryToFileTransition() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("dir/child.txt", "before");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localContent("/dir/child.txt")).isEqualTo("before");
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        remoteGit.rm().addFilepattern("dir/child.txt").call();
        Files.deleteIfExists(gitWorkTree.toPath().resolve("dir"));
        commitToRemote("dir", "file");
        remoteGit.rm().addFilepattern("dir").call();
        commitToRemote("dir/child.txt", "after");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localRepo.find(baseline.forward(1), "/dir").join().get("/dir").contentAsText().trim())
                .isEqualTo("file");
        assertThat(localContent("/dir/child.txt")).isEqualTo("after");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void upstreamDeletionDuringReplayIsPickedUpByNextRun() throws Exception {
        final DefaultGitMirror mirror = newMirror("/", true);
        commitToRemote("deleted.txt", "remove me");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);

        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        final CommandExecutor executor =
                new InterveningRemoteChangeExecutor(
                        pmExtension.executor(), new ArrayList<>(), () -> {
                            removeFromRemote("deleted.txt");
                            return null;
                        });

        assertThat(mirrorRemoteToLocal(mirror, executor).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(2));
        assertThat(localContent("/deleted.txt")).isEqualTo("remove me");

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(3));
        assertThat(localRepo.find(Revision.HEAD, "/deleted.txt").join()).isEmpty();
    }

    @Test
    void snapshotUsesTheRevisionItReadAsItsBase() throws Exception {
        final DefaultGitMirror mirror = newMirror("/");
        commitToRemote("initial.txt", "0");
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);
        final List<Revision> baseRevisions = new ArrayList<>();
        final CommandExecutor executor = new CapturingCommandExecutor(pmExtension.executor(), baseRevisions);

        assertThat(mirrorRemoteToLocal(mirror, executor).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(baseRevisions).containsExactly(baseline);
    }

    @ValueSource(booleans = { false, true })
    @ParameterizedTest
    void interveningCommitDuringFetchFailsAndNextRunSucceeds(boolean preserveRemoteCommitHistory)
            throws Exception {
        final DefaultGitMirror mirror = newMirror("/", preserveRemoteCommitHistory);
        commitToRemote("first.txt", "1");
        final Revision baseline = localRepo.normalizeNow(Revision.HEAD);
        final List<Revision> baseRevisions = new ArrayList<>();
        final CommandExecutor executor = new CapturingCommandExecutor(pmExtension.executor(), baseRevisions);
        final AtomicBoolean insertedLocalCommit = new AtomicBoolean();
        final Consumer<TransportCommand<?, ?>> configurator = command -> {
            if (insertedLocalCommit.compareAndSet(false, true)) {
                pmExtension.executor().execute(
                        Command.push(Author.SYSTEM, projectName, REPO_FOO, Revision.HEAD,
                                     "Local change", "", Markup.PLAINTEXT,
                                     Change.ofTextUpsert("/outside.txt", "local")))
                           .join();
            }
        };
        final URIish remoteUri = new URIish(gitUri.substring("git+".length()));
        try (GitWithAuth git = mirror.openGit(workDir, remoteUri, configurator)) {
            assertThatThrownBy(() -> mirror.mirrorRemoteToLocal(
                    git, executor, MAX_NUM_FILES, MAX_NUM_BYTES, Instant.now()))
                    .hasRootCauseInstanceOf(ChangeConflictException.class);
        }
        assertThat(baseRevisions).containsExactly(baseline);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(baseline.forward(1));
        assertThat(localContent("/outside.txt")).isEqualTo("local");
        assertThat(localRepo.find(Revision.HEAD, "/first.txt").join()).isEmpty();
        assertThat(localRepo.find(Revision.HEAD, "/mirror_state.json").join()).isEmpty();

        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.normalizeNow(Revision.HEAD))
                .isEqualTo(baseline.forward(preserveRemoteCommitHistory ? 3 : 2));
        assertThat(localContent("/first.txt")).isEqualTo("1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @ValueSource(booleans = { false, true })
    @ParameterizedTest
    void smallChangeIsMirroredEvenIfTheWholeTreeExceedsTheLimits(boolean preserveRemoteCommitHistory)
            throws Exception {
        final DefaultGitMirror mirror = newMirror("/target", preserveRemoteCommitHistory);
        // Grow the tree step by step so that every single run stays under the limits.
        for (int i = 0; i < 4; i++) {
            addFilesToRemote("batch" + i, 10, 40_000);
            assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        }
        // 40 files (> 32) and 1.6 MB (> 1 MiB) are mirrored now.

        commitToRemote("batch0/0.txt", "changed");
        final List<List<String>> pushedPaths = new ArrayList<>();
        assertThat(mirrorRemoteToLocal(mirror, capturePushedPaths(pushedPaths)).mirrorStatus())
                .isEqualTo(MirrorStatus.SUCCESS);
        // Only the changed file and the mirror state are pushed, and therefore replicated.
        assertThat(pushedPaths).hasSize(1);
        assertThat(pushedPaths.get(0))
                .containsExactlyInAnyOrder("/target/batch0/0.txt", "/target/mirror_state.json");
        assertThat(localContent("/target/batch0/0.txt")).isEqualTo("changed");
        assertLocalMatchesRemote("/target");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
    }

    @Test
    void fullMirrorPushesOnlyTheDifference() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        for (int i = 0; i < 4; i++) {
            addFilesToRemote("batch" + i, 10, 40_000);
            assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        }

        // Lose both the fetch cache and the mirror state, and modify the local content.
        workDir = new File(tempDir.getRoot().toFile(), "empty-work-dir");
        pushToLocal(Change.ofRemoval("/target/mirror_state.json"),
                    Change.ofRemoval("/target/batch1/1.txt"),
                    Change.ofTextUpsert("/target/batch2/2.txt", "modified locally"),
                    Change.ofTextUpsert("/target/unknown.txt", "added locally"));

        final List<List<String>> pushedPaths = new ArrayList<>();
        assertThat(mirrorRemoteToLocal(mirror, capturePushedPaths(pushedPaths)).mirrorStatus())
                .isEqualTo(MirrorStatus.SUCCESS);
        assertThat(pushedPaths).hasSize(1);
        assertThat(pushedPaths.get(0)).containsExactlyInAnyOrder(
                "/target/batch1/1.txt", "/target/batch2/2.txt", "/target/unknown.txt",
                "/target/mirror_state.json");
        assertLocalMatchesRemote("/target");
    }

    @Test
    void localModificationIsRestoredWithAnUnrelatedRemoteChange() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);

        // The tree diff between the remote commits does not contain first.txt.
        pushToLocal(Change.ofTextUpsert("/target/first.txt", "modified locally"));
        commitToRemote("second.txt", "2-1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertLocalMatchesRemote("/target");
    }

    @CsvSource({ "33, 1, 32 files", "2, 600000, 1048576 bytes" })
    @ParameterizedTest
    void changeLargerThanTheLimitFailsWithoutStaging(int numFiles, int size, String expected)
            throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        addFilesToRemote("a", numFiles, size);
        final Revision head = localRepo.normalizeNow(Revision.HEAD);
        assertThatThrownBy(() -> mirrorRemoteToLocal(mirror))
                .hasStackTraceContaining("contains more than " + expected);
        assertThat(localRepo.normalizeNow(Revision.HEAD)).isEqualTo(head);
    }

    @Test
    void stagedFilesOfRemoteAreNotMirrored() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        commitToRemote(".mirror_staging/foo/files/a.txt", "staged");
        commitToRemote("a.txt", "a");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.find(Revision.HEAD, "/**").join().keySet())
                .contains("/target/a.txt")
                .noneMatch(path -> path.contains(".mirror_staging"));
    }

    @ValueSource(strings = { "my mirror", "a/b", "../a", "a,b", "a.", "a@b" })
    @ParameterizedTest
    void mirrorIdUnusableAsFileName(String mirrorId) throws Exception {
        final DefaultGitMirror mirror = newMirror(mirrorId, "/target", false);
        commitToRemote("first.txt", "1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);

        mirror.enableStaging(100, 10 * MAX_NUM_BYTES);
        addFilesToRemote("a", MAX_NUM_FILES + 1, 10);
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertLocalMatchesRemote("/target");
        assertThat(localRepo.find(Revision.HEAD, "/.mirror_staging/**").join()).isEmpty();
    }

    @ValueSource(strings = { "/state.json/child.txt", "/state.json", "" })
    @ParameterizedTest
    void unexpectedStagingStateIsDiscarded(String path) throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        mirror.enableStaging(100, 10 * MAX_NUM_BYTES);
        final String stagingPath = "/.mirror_staging/mirror-id" + path;
        pushToLocal(path.endsWith(".json") ? Change.ofJsonUpsert(stagingPath, "[]")
                                           : Change.ofTextUpsert(stagingPath, "unexpected"));
        addFilesToRemote("a", MAX_NUM_FILES + 1, 10);
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertLocalMatchesRemote("/target");
        assertThat(localRepo.find(Revision.HEAD, "/.mirror_staging/**").join()).isEmpty();
    }

    @Test
    void failureToRemoveStagedFilesDoesNotFailUpToDateMirror() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        commitToRemote("first.txt", "1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        pushToLocal(Change.ofJsonUpsert("/.mirror_staging/mirror-id/state.json", "{}"));

        final CommandExecutor executor = new CapturingCommandExecutor(
                pmExtension.executor(), new ArrayList<>()) {
            @Override
            public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
                return CompletableFutures.exceptionallyCompletedFuture(new ChangeConflictException("conflict"));
            }
        };
        assertThat(mirrorRemoteToLocal(mirror, executor).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);

        // The next run removes the staged files.
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.UP_TO_DATE);
        assertThat(localRepo.find(Revision.HEAD, "/.mirror_staging/**").join()).isEmpty();
    }

    @Test
    void missingPreviousCommitFallsBackToFullMirror() throws Exception {
        final DefaultGitMirror mirror = newMirror("/");
        commitToRemote("first.txt", "1");
        commitToRemote("second.txt", "2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);

        // Push enough commits so that the previous one is outside the shallow fetch of the new cache.
        removeFromRemote("first.txt");
        for (int i = 0; i < 5; i++) {
            commitToRemote("second.txt", "2-" + i);
        }
        workDir = new File(tempDir.getRoot().toFile(), "empty-work-dir");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertLocalMatchesRemote("/");
    }

    @Test
    void forcePushedRemoteIsMirrored() throws Exception {
        final DefaultGitMirror mirror = newMirror("/");
        commitToRemote("base.txt", "0");
        commitToRemote("dropped.txt", "1");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);

        remoteGit.reset().setMode(ResetType.HARD).setRef("HEAD^").call();
        commitToRemote("added.txt", "2");
        assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(localRepo.find(Revision.HEAD, "/dropped.txt").join()).isEmpty();
        assertLocalMatchesRemote("/");
    }

    @Test
    void randomChangesAlwaysMatchTheRemote() throws Exception {
        final DefaultGitMirror mirror = newMirror("/target");
        final Random random = new Random(42);
        final String[] extensions = { "txt", "json", "yaml" };
        for (int round = 0; round < 25; round++) {
            for (int i = 0; i < 5; i++) {
                final String path = "d" + random.nextInt(3) + "/f" + random.nextInt(4) + '.' +
                                    extensions[random.nextInt(3)];
                if (random.nextInt(3) == 0 && new File(gitWorkTree, path).exists()) {
                    removeFromRemote(path);
                } else {
                    commitToRemote(path, "{\"a\": " + random.nextInt() + "}\r\n");
                }
            }
            if (random.nextInt(5) == 0) {
                pushToLocal(Change.ofTextUpsert("/target/local.txt", Integer.toString(round)));
            }
            assertThat(mirrorRemoteToLocal(mirror).mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
            assertLocalMatchesRemote("/target");
        }
    }

    private void addFilesToRemote(String dir, int numFiles, int size) throws Exception {
        for (int i = 0; i < numFiles; i++) {
            final File file = new File(gitWorkTree, dir + '/' + i + ".txt");
            file.getParentFile().mkdirs();
            Files.write(file.toPath(), Strings.repeat(Integer.toString(i % 10), size).getBytes(UTF_8));
        }
        remoteGit.add().addFilepattern(dir).call();
        remoteGit.commit().setMessage("Add " + dir).call();
    }

    private void pushToLocal(Change<?>... changes) {
        pmExtension.executor().execute(
                Command.push(Author.SYSTEM, projectName, REPO_FOO, Revision.HEAD, "Local change", "",
                             Markup.PLAINTEXT, changes)).join();
    }

    private static CommandExecutor capturePushedPaths(List<List<String>> pushedPaths) {
        return new CapturingCommandExecutor(pmExtension.executor(), new ArrayList<>()) {
            @Override
            public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
                if (command instanceof AbstractPushCommand) {
                    pushedPaths.add(((AbstractPushCommand<?>) command).changes().stream().map(Change::path)
                                                                      .collect(Collectors.toList()));
                }
                return super.execute(ctx, command);
            }
        };
    }

    /**
     * Compares the whole mirrored content with the working tree of the remote repository.
     */
    private void assertLocalMatchesRemote(String localPath) throws Exception {
        final String prefix = "/".equals(localPath) ? "/" : localPath + '/';
        final Map<String, String> expected = new HashMap<>();
        try (Stream<Path> paths = Files.walk(gitWorkTree.toPath())) {
            for (Path path : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                final String relative = gitWorkTree.toPath().relativize(path).toString()
                                                   .replace(File.separatorChar, '/');
                if (!relative.startsWith(".git/")) {
                    String content = new String(Files.readAllBytes(path), UTF_8).replace("\r", "");
                    if (!content.isEmpty() && !content.endsWith("\n")) {
                        content += '\n';
                    }
                    expected.put(prefix + relative, content);
                }
            }
        }
        final Map<String, String> actual = new HashMap<>();
        localRepo.find(Revision.HEAD, prefix + "**").join().forEach((path, entry) -> {
            if (entry.type() != EntryType.DIRECTORY && !path.endsWith("mirror_state.json")) {
                actual.put(path, entry.rawContent());
            }
        });
        assertThat(actual).isEqualTo(expected);
    }

    private DefaultGitMirror newMirror(String localPath) {
        return newMirror(localPath, false);
    }

    private DefaultGitMirror newMirror(String localPath, boolean preserveRemoteCommitHistory) {
        return newMirror("mirror-id", localPath, preserveRemoteCommitHistory);
    }

    private DefaultGitMirror newMirror(String mirrorId, String localPath,
                                       boolean preserveRemoteCommitHistory) {
        return (DefaultGitMirror) new GitMirrorProvider().newMirror(
                new MirrorContext(mirrorId, true, EVERY_MINUTE, MirrorDirection.REMOTE_TO_LOCAL,
                                  Credential.NONE, localRepo, localPath, URI.create(gitUri), null, null,
                                  preserveRemoteCommitHistory, false, ImmutableMap.of()));
    }

    private MirrorResult mirrorRemoteToLocal(DefaultGitMirror mirror) throws Exception {
        return mirrorRemoteToLocal(mirror, pmExtension.executor());
    }

    private MirrorResult mirrorRemoteToLocal(DefaultGitMirror mirror, CommandExecutor executor)
            throws Exception {
        final Consumer<TransportCommand<?, ?>> recorder =
                command -> transportCommands.add(command.getClass().getSimpleName());
        final URIish remoteUri = new URIish(gitUri.substring("git+".length()));
        try (GitWithAuth git = mirror.openGit(workDir, remoteUri, recorder)) {
            return mirror.mirrorRemoteToLocal(git, executor, MAX_NUM_FILES, MAX_NUM_BYTES,
                                              Instant.now());
        }
    }

    private void commitToRemote(String path, String content) throws Exception {
        final File file = Paths.get(gitWorkTree.getAbsolutePath(), path.split("/")).toFile();
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes(UTF_8));
        remoteGit.add().addFilepattern(path).call();
        remoteGit.commit().setMessage("Add " + path).call();
    }

    private void removeFromRemote(String path) throws Exception {
        remoteGit.rm().addFilepattern(path).call();
        remoteGit.commit().setMessage("Remove " + path).call();
    }

    private String localContent(String path) {
        return localRepo.find(Revision.HEAD, path).join().get(path).contentAsText().trim();
    }

    private static class CapturingCommandExecutor implements CommandExecutor {

        private final CommandExecutor delegate;
        private final List<Revision> baseRevisions;

        private CapturingCommandExecutor(CommandExecutor delegate, List<Revision> baseRevisions) {
            this.delegate = delegate;
            this.baseRevisions = baseRevisions;
        }

        @Override
        public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
            if (command instanceof AbstractPushCommand) {
                baseRevisions.add(((AbstractPushCommand<?>) command).baseRevision());
            }
            return delegate.execute(ctx, command);
        }

        @Override
        public int replicaId() {
            return delegate.replicaId();
        }

        @Override
        public boolean isStarted() {
            return delegate.isStarted();
        }

        @Override
        public CompletableFuture<Void> start() {
            return delegate.start();
        }

        @Override
        public CompletableFuture<Void> stop() {
            return delegate.stop();
        }

        @Override
        public boolean isWritable() {
            return delegate.isWritable();
        }

        @Override
        public void setWritable(boolean writable) {
            delegate.setWritable(writable);
        }

        @Override
        public CommandExecutorStatusManager statusManager() {
            return delegate.statusManager();
        }
    }

    private final class InterveningCommitExecutor extends CapturingCommandExecutor {

        private final Change<?> change;
        private boolean insertedLocalCommit;

        private InterveningCommitExecutor(CommandExecutor delegate, List<Revision> baseRevisions,
                                          Change<?> change) {
            super(delegate, baseRevisions);
            this.change = change;
        }

        @Override
        public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
            final CompletableFuture<T> result = super.execute(ctx, command);
            if (insertedLocalCommit || !(command instanceof AbstractPushCommand)) {
                return result;
            }
            insertedLocalCommit = true;
            return result.thenCompose(value ->
                    pmExtension.executor().execute(
                            Command.push(Author.SYSTEM, projectName, REPO_FOO, Revision.HEAD,
                                         "Local change", "", Markup.PLAINTEXT,
                                         change))
                               .thenApply(unused -> value));
        }
    }

    private static final class InterveningRemoteChangeExecutor extends CapturingCommandExecutor {

        private final Callable<Void> change;
        private boolean changedRemote;

        private InterveningRemoteChangeExecutor(CommandExecutor delegate, List<Revision> baseRevisions,
                                                Callable<Void> change) {
            super(delegate, baseRevisions);
            this.change = change;
        }

        @Override
        public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
            final CompletableFuture<T> result = super.execute(ctx, command);
            if (changedRemote || !(command instanceof AbstractPushCommand)) {
                return result;
            }
            changedRemote = true;
            return result.thenApply(value -> {
                try {
                    change.call();
                    return value;
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
        }
    }

    private static final class FailingCommandExecutor extends CapturingCommandExecutor {

        private int remainingSuccessfulPushes;

        private FailingCommandExecutor(CommandExecutor delegate, int remainingSuccessfulPushes) {
            super(delegate, new ArrayList<>());
            this.remainingSuccessfulPushes = remainingSuccessfulPushes;
        }

        @Override
        public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
            if (command instanceof AbstractPushCommand && remainingSuccessfulPushes-- == 0) {
                final CompletableFuture<T> failure = new CompletableFuture<>();
                failure.completeExceptionally(new IllegalStateException("expected replay failure"));
                return failure;
            }
            return super.execute(ctx, command);
        }
    }
}
