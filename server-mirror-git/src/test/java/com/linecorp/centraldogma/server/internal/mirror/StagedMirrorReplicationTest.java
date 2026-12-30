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
import static org.awaitility.Awaitility.await;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.ChangeConflictException;
import com.linecorp.centraldogma.common.ChangeType;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryType;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.server.CentralDogma;
import com.linecorp.centraldogma.server.command.AbstractPushCommand;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.command.CommandExecutorStatusManager;
import com.linecorp.centraldogma.server.command.ExecutionContext;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.mirror.MirrorContext;
import com.linecorp.centraldogma.server.mirror.MirrorDirection;
import com.linecorp.centraldogma.server.mirror.MirrorStatus;
import com.linecorp.centraldogma.server.storage.repository.Repository;
import com.linecorp.centraldogma.testing.internal.CentralDogmaReplicationExtension;
import com.linecorp.centraldogma.testing.internal.TemporaryFolderExtension;

/**
 * Makes sure that no file is lost, duplicated or partially exposed on any replica of a ZooKeeper cluster when
 * the changes exceed the limits.
 */
class StagedMirrorReplicationTest {

    private static final int MAX_NUM_FILES = 8;
    private static final long MAX_NUM_BYTES = 2000;
    private static final int MAX_NUM_STAGED_FILES = 1000;
    private static final long MAX_NUM_STAGED_BYTES = 200000;
    private static final String REPO = "foo";
    private static final String STAGING = "/.mirror_staging/mirror-id";

    private static final AtomicInteger projectCounter = new AtomicInteger();

    @RegisterExtension
    static final CentralDogmaReplicationExtension cluster = new CentralDogmaReplicationExtension(3);

    @RegisterExtension
    final TemporaryFolderExtension tempDir = new TemporaryFolderExtension() {
        @Override
        protected boolean runForEachTest() {
            return true;
        }
    };

    private String project;
    private File gitWorkTree;
    private Git remoteGit;
    private String gitUri;
    private int cacheGeneration;
    private String mirrorId = "mirror-id";
    private boolean stagingEnabled = true;
    // The paths staged by the commands that were actually applied since the last publish.
    private final List<String> stagedPaths = new ArrayList<>();
    private int maxFilesInPush;
    private long maxBytesInPush;

    @BeforeEach
    void setUp() throws Exception {
        project = "project" + projectCounter.incrementAndGet();
        gitWorkTree = new File(tempDir.getRoot().toFile(), "remote").getAbsoluteFile();
        final org.eclipse.jgit.lib.Repository gitRepo =
                new FileRepositoryBuilder().setWorkTree(gitWorkTree).build();
        gitRepo.create();
        final StoredConfig config = gitRepo.getConfig();
        config.setBoolean("commit", null, "gpgsign", false);
        config.save();
        remoteGit = Git.wrap(gitRepo);
        commit("Initial commit");
        gitUri = "git+file://" + gitWorkTree.getPath() + "/.git";
        executor(0).execute(Command.createProject(Author.SYSTEM, project)).join();
        executor(0).execute(Command.createRepository(Author.SYSTEM, project, REPO)).join();
        awaitReplicated(0, 1, 2);
    }

    @AfterEach
    void restartStoppedReplicas() {
        for (int i = 0; i < 3; i++) {
            if (dogma(i).projectManager() == null) {
                dogma(i).start().join();
            }
        }
    }

    @ValueSource(strings = { "/target", "/" })
    @ParameterizedTest
    void bootstrap(String localPath) throws Exception {
        writeFiles("a", 30, 100);
        writeFiles("b", 20, 300);
        commit("Add files");
        assertThat(mirror(0, localPath)).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(stagedPaths).hasSize(50).doesNotHaveDuplicates();
        assertThat(maxFilesInPush).isLessThanOrEqualTo(MAX_NUM_FILES);
        assertThat(maxBytesInPush).isLessThanOrEqualTo(MAX_NUM_BYTES);
        verifyAll(localPath, 0, 1, 2);
        // All replicas agree that there's nothing to do.
        for (int i = 0; i < 3; i++) {
            assertThat(mirror(i, localPath)).isEqualTo(MirrorStatus.UP_TO_DATE);
        }
    }

    @Test
    void largeChangeOnExistingFiles() throws Exception {
        writeFiles("a", 30, 100);
        write("dir/child.txt", "child");
        write("file", "file");
        commit("Add files");
        mirror(0, "/target");

        // Modify, add, remove and swap a file with a directory at once.
        for (int i = 0; i < 20; i++) {
            write("a/" + i + ".txt", "modified-" + i);
        }
        for (int i = 20; i < 25; i++) {
            remove("a/" + i + ".txt");
        }
        remove("dir/child.txt");
        write("dir", "now a file");
        remove("file");
        write("file/child.json", "{\"a\": 1}");
        write("same-content.txt", "modified-1");
        commit("Large change");
        stagedPaths.clear();
        assertThat(mirror(1, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        // The unchanged files are not transferred.
        assertThat(stagedPaths).hasSize(23).doesNotHaveDuplicates();
        verifyAll("/target", 0, 1, 2);
    }

    @CsvSource({ "true, 0", "true, 2", "true, 4", "false, 0", "false, 2", "false, 4", "true, 5", "false, 5" })
    @ParameterizedTest
    void anotherReplicaResumesAfterFailure(boolean applied, int failAt) throws Exception {
        // 40 files with the limit of 8: 5 staging commits (0..4) and a publishing commit (5).
        writeFiles("a", 40, 50);
        commit("Add files");
        final AtomicInteger count = new AtomicInteger();
        assertThatThrownBy(() -> mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() != failAt) {
                return next.get();
            }
            if (applied) {
                // The command is replicated but the caller does not know it.
                next.get().join();
            }
            return failed();
        }, true)).hasStackTraceContaining("injected failure");
        verifyVisibleRevisions("/target", 1);

        // The new leader does not have the fetch cache.
        cacheGeneration++;
        assertThat(mirror(1, "/target")).isEqualTo(applied && failAt == 5 ? MirrorStatus.UP_TO_DATE
                                                                          : MirrorStatus.SUCCESS);
        // Every file was transferred exactly once.
        assertThat(stagedPaths).hasSize(40).doesNotHaveDuplicates();
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void targetChangesWhileStagingIsInterrupted() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        failAt(0, "/target", 3);

        // The files staged for the old commit must not leak into the new one.
        remove("a/0.txt");
        write("a/1.txt", "newer");
        commit("Newer commit");
        assertThat(mirror(2, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void abandonedStagingIsRemoved() throws Exception {
        write("base.txt", "base");
        commit("Base");
        mirror(0, "/target");
        writeFiles("a", 40, 50);
        commit("Large");
        failAt(0, "/target", 3);
        assertThat(stagingExists(0)).isTrue();

        // The large change is reverted by a small one.
        for (int i = 0; i < 40; i++) {
            remove("a/" + i + ".txt");
        }
        write("base.txt", "base2");
        commit("Small");
        assertThat(mirror(1, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);

        // The remote goes back to the commit mirrored already.
        final ObjectId mirrored = remoteGit.getRepository().resolve("HEAD");
        writeFiles("b", 40, 50);
        commit("Large again");
        failAt(1, "/target", 3);
        remoteGit.reset().setMode(ResetType.HARD)
                 .setRef(mirrored.name()).call();
        assertThat(mirror(0, "/target")).isEqualTo(MirrorStatus.UP_TO_DATE);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void unrelatedCommitsDoNotInterruptStaging() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        final AtomicInteger count = new AtomicInteger();
        assertThat(mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() % 2 == 0) {
                // Pushed from another replica right before each staging or publishing commit.
                pushLocal(1, Change.ofTextUpsert("/other/" + count + ".txt", "x"));
            }
            return next.get();
        }, true)).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(stagedPaths).hasSize(40).doesNotHaveDuplicates();
        verifyAll("/target", 0, 1, 2);
        assertThat(files(repo(2), Revision.HEAD, "/other/").size()).isGreaterThan(2);
    }

    @ValueSource(ints = { 2, 5 })
    @ParameterizedTest
    void localModificationWhileStaging(int at) throws Exception {
        write("base.txt", "base");
        commit("Base");
        mirror(0, "/target");
        writeFiles("a", 40, 50);
        commit("Add files");
        final AtomicInteger count = new AtomicInteger();
        assertThatThrownBy(() -> mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() == at) {
                pushLocal(1, Change.ofTextUpsert("/target/base.txt", "modified"),
                          Change.ofTextUpsert("/target/a/1.txt", "modified"),
                          Change.ofTextUpsert("/target/unknown.txt", "unknown"));
            }
            return next.get();
        }, true)).hasStackTraceContaining("ChangeConflictException");

        assertThat(mirror(2, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyHead("/target", 0, 1, 2);
        assertThat(stagedPaths).filteredOn(path -> path.contains("/a/")).hasSize(40)
                               .doesNotHaveDuplicates();
    }

    @Test
    void modifiedStagingIsNotTrusted() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        failAt(0, "/target", 3);
        pushLocal(1, Change.ofTextUpsert(STAGING + "/files/target/a/0.txt", "corrupted"),
                  Change.ofRemoval(STAGING + "/files/target/a/1.txt"),
                  Change.ofTextUpsert(STAGING + "/files/target/injected.txt", "injected"));
        assertThat(mirror(0, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void invalidFileDoesNotAccumulateCommits() throws Exception {
        final Revision head = repo(0).normalizeNow(Revision.HEAD);
        writeFiles("a", 40, 50);
        write("a/z.json", "{ invalid");
        commit("Add an invalid file");
        for (int i = 0; i < 3; i++) {
            // The remote keeps moving.
            write("a/0.txt", "moved-" + i);
            commit("Move " + i);
            assertThatThrownBy(() -> mirror(0, "/target")).isInstanceOf(Exception.class);
        }
        assertThat(repo(0).normalizeNow(Revision.HEAD)).isEqualTo(head);
        verifyVisibleRevisions("/target", 0);

        write("a/z.json", "{}");
        commit("Fix");
        assertThat(mirror(0, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void tooLargeFileFailsWithoutStaging() throws Exception {
        writeFiles("a", 40, 50);
        write("huge.txt", Strings.repeat("x", (int) MAX_NUM_BYTES + 1));
        commit("Add a huge file");
        final Revision head = repo(0).normalizeNow(Revision.HEAD);
        assertThatThrownBy(() -> mirror(0, "/target"))
                .hasMessageContaining("bytes in a single file: /target/huge.txt");
        assertThat(repo(0).normalizeNow(Revision.HEAD)).isEqualTo(head);
    }

    @Test
    void changesExceedingStagedLimitsFailWithoutStaging() throws Exception {
        final Revision head = repo(0).normalizeNow(Revision.HEAD);
        writeFiles("a", 150, 1500);
        commit("Too many bytes");
        assertThatThrownBy(() -> mirror(0, "/target"))
                .hasStackTraceContaining("contains more than " + MAX_NUM_STAGED_BYTES + " bytes");
        assertThat(repo(0).normalizeNow(Revision.HEAD)).isEqualTo(head);

        writeFiles("b", MAX_NUM_STAGED_FILES, 10);
        commit("Too many files");
        assertThatThrownBy(() -> mirror(0, "/target"))
                .hasStackTraceContaining("contains more than " + MAX_NUM_STAGED_FILES + " files");
        assertThat(repo(0).normalizeNow(Revision.HEAD)).isEqualTo(head);
    }

    @Test
    void stagedFilesAreRemovedWhenStagingIsDisabled() throws Exception {
        writeFiles("a", 40, 50);
        commit("Large");
        failAt(0, "/target", 3);
        assertThat(stagingExists(0)).isTrue();

        stagingEnabled = false;
        assertThatThrownBy(() -> mirror(1, "/target"))
                .hasStackTraceContaining("contains more than " + MAX_NUM_FILES + " files");
        awaitReplicated(0, 1, 2);
        assertThat(stagingExists(0)).isFalse();
        // Does not push a commit again.
        final Revision head = repo(1).normalizeNow(Revision.HEAD);
        assertThatThrownBy(() -> mirror(1, "/target")).isInstanceOf(Exception.class);
        assertThat(repo(1).normalizeNow(Revision.HEAD)).isEqualTo(head);

        stagingEnabled = true;
        assertThat(mirror(0, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void sameMirrorRunsOnTwoReplicas() throws Exception {
        for (int round = 0; round < 5; round++) {
            for (int i = 0; i < 40; i++) {
                write("a/" + i + ".txt", round + "-" + i);
            }
            commit("Round " + round);
            final List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final int replica = i;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        mirror(replica, "/target", (command, next) -> next.get(), false);
                    } catch (Exception ignored) {
                        // One of them may fail with a conflict.
                    }
                }));
            }
            futures.forEach(CompletableFuture::join);
            mirror(2, "/target");
            verifyAll("/target", 0, 1, 2);
        }
    }

    @Test
    void stoppedReplicaCatchesUp() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        final AtomicInteger count = new AtomicInteger();
        assertThat(mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() == 2) {
                dogma(2).stop().join();
            }
            return next.get();
        }, true)).isEqualTo(MirrorStatus.SUCCESS);
        for (int i = 0; i < 30; i++) {
            write("a/" + i + ".txt", "modified-" + i);
        }
        commit("Modify files");
        assertThat(mirror(1, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1);

        dogma(2).start().join();
        verifyAll("/target", 0, 1, 2);
        write("a/0.txt", "after restart");
        commit("After restart");
        assertThat(mirror(2, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    /**
     * The staged files must not be visible even if the whole repository is mirrored and watched.
     */
    @CsvSource(delimiter = '|', value = { "/ | /**", "/ | *.txt", "/ | /*/*.txt,/**", "/target | /**",
                                          "/target | *.txt" })
    @ParameterizedTest
    void stagedFilesAreHidden(String localPath, String pathPattern) throws Exception {
        write("a/0.txt", "old");
        commit("Base");
        mirror(0, localPath);
        awaitReplicated(0, 1, 2);
        final Revision before = repo(2).normalizeNow(Revision.HEAD);
        final Map<String, String> oldFiles = find(repo(2), before, pathPattern);
        writeFiles("a", 40, 50);
        commit("Add files");

        final CompletableFuture<Revision> watch = repo(2).watch(before, pathPattern);
        final AtomicInteger count = new AtomicInteger();
        mirror(0, localPath, (command, next) -> {
            awaitReplicated(0, 2);
            for (int i : new int[] { 0, 2 }) {
                assertThat(find(repo(i), Revision.HEAD, pathPattern)).isEqualTo(oldFiles);
                assertThat(repo(i).diff(before, Revision.HEAD, pathPattern).join()).isEmpty();
                assertThat(repo(i).findLatestRevision(before, pathPattern).join()).isNull();
                assertThat(stagingExists(i)).isEqualTo(count.get() > 0);
            }
            assertThat(watch).isNotDone();
            count.incrementAndGet();
            return next.get();
        }, true);
        assertThat(count).hasValue(6);
        await().untilAsserted(() -> assertThat(watch).isDone());
        assertThat(watch.join()).isEqualTo(repo(0).normalizeNow(Revision.HEAD));
        // Every revision still has a commit for the callers that expect it.
        assertThat(repo(2).history(new Revision(1), Revision.HEAD, "/**").join())
                .hasSize(watch.join().major());
        verifyAll(localPath, 0, 1, 2);
    }

    @Test
    void watcherIsNotifiedOnce() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        final Revision before = repo(2).normalizeNow(Revision.HEAD);
        final CompletableFuture<Revision> watch = repo(2).watch(before, "/target/**");
        final CompletableFuture<Void> stagedOnly = new CompletableFuture<>();
        final AtomicInteger count = new AtomicInteger();
        mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() == 5) {
                // Staged everything but not published yet.
                awaitReplicated(0, 2);
                assertThat(watch).isNotDone();
                stagedOnly.complete(null);
            }
            return next.get();
        }, true);
        assertThat(stagedOnly).isDone();
        await().untilAsserted(() -> assertThat(watch).isDone());
        assertThat(files(repo(2), watch.join(), "/target/")).hasSize(41);
        final Revision published = repo(0).normalizeNow(Revision.HEAD);
        assertThat(watch.join()).isEqualTo(published);
    }

    @CsvSource({ "1, false", "2, false", "3, false", "4, true", "5, true" })
    @ParameterizedTest
    void randomFaults(long seed, boolean preserveHistory) throws Exception {
        final Random random = new Random(seed);
        int conflicts = 0;
        int failures = 0;
        for (int round = 0; round < 25; round++) {
            final int commits = 1 + random.nextInt(preserveHistory ? 3 : 1);
            for (int c = 0; c < commits; c++) {
                final int numEdits = random.nextInt(4) == 0 ? 60 : 1 + random.nextInt(12);
                for (int i = 0; i < numEdits; i++) {
                    final String path = "d" + random.nextInt(4) + "/f" + random.nextInt(15) +
                                        (random.nextBoolean() ? ".txt" : ".json");
                    if (random.nextInt(4) == 0) {
                        remove(path);
                    } else {
                        write(path, "{\"v\": \"" + random.nextInt() +
                                    Strings.repeat("y", random.nextInt(200)) + "\"}");
                    }
                }
                commit("Round " + round);
            }

            boolean done = false;
            for (int attempt = 0; !done; attempt++) {
                assertThat(attempt).isLessThan(100);
                if (random.nextInt(5) == 0) {
                    cacheGeneration++;
                }
                final int faultRate = attempt < 20 ? 6 : Integer.MAX_VALUE;
                try {
                    mirror(random.nextInt(3), "/target", (command, next) -> {
                        switch (random.nextInt(faultRate)) {
                            case 0:
                                return failed();
                            case 1:
                                next.get().join();
                                return failed();
                            case 2:
                                pushLocal(random.nextInt(3),
                                          Change.ofTextUpsert("/other.txt", "" + random.nextInt()));
                                return next.get();
                            default:
                                return next.get();
                        }
                    }, preserveHistory, true);
                    done = true;
                } catch (Exception e) {
                    // A replica that is behind fails with a conflict safely and succeeds later.
                    if (Exceptions.peel(e) instanceof ChangeConflictException) {
                        conflicts++;
                    } else {
                        assertThat(e).hasStackTraceContaining("injected failure");
                        failures++;
                    }
                }
            }
        }
        verifyAll("/target", 0, 1, 2);
        System.err.printf("RANDOM seed=%d preserve=%s revisions=%s staged=%d failures=%d conflicts=%d%n",
                          seed, preserveHistory, repo(0).normalizeNow(Revision.HEAD).text(),
                          stagedPaths.size(), failures, conflicts);
        assertThat(stagedPaths).isNotEmpty();
        assertThat(failures).isPositive();
    }

    @Test
    void leaderIsStoppedWhileStaging() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        final AtomicInteger count = new AtomicInteger();
        assertThatThrownBy(() -> mirror(0, "/target", (command, next) -> {
            if (count.getAndIncrement() == 3) {
                dogma(0).stop().join();
            }
            return next.get();
        }, true)).isInstanceOf(Exception.class);
        cacheGeneration++;
        assertThat(mirror(1, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(stagedPaths).hasSize(40).doesNotHaveDuplicates();
        verifyAll("/target", 1, 2);
        dogma(0).start().join();
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void stagedFilesWithoutState() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        failAt(0, "/target", 3);
        pushLocal(0, Change.ofRemoval(STAGING + "/state.json"));
        assertThat(mirror(1, "/target")).isEqualTo(MirrorStatus.SUCCESS);
        verifyAll("/target", 0, 1, 2);
    }

    @Test
    void stagedFilesAreNotMirroredToRemote() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        pushLocal(0, Change.ofTextUpsert("/other.txt", "other"));
        awaitReplicated(0, 1, 2);
        failAt(0, "/target", 3);
        assertThat(stagingExists(0)).isTrue();

        // Another mirror pushes the whole repository to a different Git repository.
        final File dir = new File(tempDir.getRoot().toFile(), "another").getAbsoluteFile();
        try (Git another = Git.init().setDirectory(dir).call()) {
            final StoredConfig config = another.getRepository().getConfig();
            config.setString("receive", null, "denyCurrentBranch", "ignore");
            config.setBoolean("commit", null, "gpgsign", false);
            config.save();
            another.commit().setMessage("Initial commit").call();
            final String uri = "git+file://" + dir.getPath() + "/.git";
            final DefaultGitMirror mirror = (DefaultGitMirror) new GitMirrorProvider().newMirror(
                    new MirrorContext("another", true, EVERY_MINUTE, MirrorDirection.LOCAL_TO_REMOTE,
                                      Credential.NONE, repo(0), "/", URI.create(uri), null, null,
                                      false, false, ImmutableMap.of()));
            try (GitWithAuth git = mirror.openGit(new File(tempDir.getRoot().toFile(), "another-cache"),
                                                  new URIish(uri.substring("git+".length())), c -> {})) {
                mirror.mirrorLocalToRemote(git, 100, 100000, Instant.now());
            }
            final List<String> paths = new ArrayList<>();
            try (RevWalk revWalk = new RevWalk(another.getRepository());
                 TreeWalk treeWalk = new TreeWalk(another.getRepository())) {
                treeWalk.addTree(revWalk.parseCommit(another.getRepository().resolve("HEAD")).getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    paths.add(treeWalk.getPathString());
                }
            }
            assertThat(paths).contains("other.txt").noneMatch(path -> path.contains("staging"));
        }
    }

    /**
     * Another mirror whose local path is the root must not remove the files being staged.
     */
    @Test
    void rootMirrorDoesNotRemoveStagedFiles() throws Exception {
        writeFiles("a", 40, 50);
        commit("Add files");
        failAt(0, "/target", 3);
        final Map<String, String> staged = files(repo(0), Revision.HEAD, "/.mirror_staging/");
        assertThat(staged).isNotEmpty();
        // The full comparison of a mirror whose ID is different.
        mirrorId = "root-mirror";
        assertThat(mirror(0, "/")).isEqualTo(MirrorStatus.SUCCESS);
        assertThat(files(repo(0), Revision.HEAD, "/.mirror_staging/")).isEqualTo(staged);
    }

    // Mirroring

    @FunctionalInterface
    private interface Fault {
        CompletableFuture<Object> apply(Command<Object> command,
                                        Supplier<CompletableFuture<Object>> next);
    }

    private static CompletableFuture<Object> failed() {
        final CompletableFuture<Object> future = new CompletableFuture<>();
        future.completeExceptionally(new IllegalStateException("injected failure"));
        return future;
    }

    private void failAt(int replica, String localPath, int at) {
        final AtomicInteger count = new AtomicInteger();
        assertThatThrownBy(() -> mirror(replica, localPath, (command, next) ->
                count.getAndIncrement() == at ? failed() : next.get(), true))
                .hasStackTraceContaining("injected failure");
    }

    private MirrorStatus mirror(int replica, String localPath) throws Exception {
        awaitReplicated(running());
        return mirror(replica, localPath, (command, next) -> next.get(), true);
    }

    private MirrorStatus mirror(int replica, String localPath, Fault fault, boolean record) throws Exception {
        return mirror(replica, localPath, fault, false, record);
    }

    private MirrorStatus mirror(int replica, String localPath, Fault fault, boolean preserveHistory,
                                boolean record) throws Exception {
        final DefaultGitMirror mirror = (DefaultGitMirror) new GitMirrorProvider().newMirror(
                new MirrorContext(mirrorId, true, EVERY_MINUTE, MirrorDirection.REMOTE_TO_LOCAL,
                                  Credential.NONE, repo(replica), localPath, URI.create(gitUri), null, null,
                                  preserveHistory, false, ImmutableMap.of()));
        if (stagingEnabled) {
            mirror.enableStaging(MAX_NUM_STAGED_FILES, MAX_NUM_STAGED_BYTES);
        }
        final File workDir = new File(tempDir.getRoot().toFile(), "cache-" + cacheGeneration + '-' + replica);
        try (GitWithAuth git = mirror.openGit(
                workDir, new URIish(gitUri.substring("git+".length())), command -> {})) {
            return mirror.mirrorRemoteToLocal(git, new FaultyExecutor(executor(replica), fault, record),
                                              MAX_NUM_FILES, MAX_NUM_BYTES, Instant.now()).mirrorStatus();
        }
    }

    private static int[] running() {
        return IntStream.range(0, 3).filter(i -> dogma(i).projectManager() != null).toArray();
    }

    private final class FaultyExecutor implements CommandExecutor {
        private final CommandExecutor delegate;
        private final Fault fault;
        private final boolean record;

        FaultyExecutor(CommandExecutor delegate, Fault fault, boolean record) {
            this.delegate = delegate;
            this.fault = fault;
            this.record = record;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CompletableFuture<T> execute(ExecutionContext ctx, Command<T> command) {
            return (CompletableFuture<T>) fault.apply((Command<Object>) command, () -> {
                final CompletableFuture<Object> future =
                        (CompletableFuture<Object>) delegate.execute(ctx, command);
                return record ? future.thenApply(result -> {
                    record((AbstractPushCommand<?>) command);
                    return result;
                }) : future;
            });
        }

        private void record(AbstractPushCommand<?> command) {
            int numFiles = 0;
            long numBytes = 0;
            for (Change<?> change : command.changes()) {
                if (change.type() == ChangeType.REMOVE || change.type() == ChangeType.RENAME ||
                    change.path().endsWith("state.json")) {
                    continue;
                }
                numFiles++;
                numBytes += change.rawContent() != null ? change.rawContent().length()
                                                        : change.contentAsText().length();
                if (change.path().startsWith(STAGING)) {
                    stagedPaths.add(change.path());
                }
            }
            maxFilesInPush = Math.max(maxFilesInPush, numFiles);
            maxBytesInPush = Math.max(maxBytesInPush, numBytes);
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

    // Verification

    private void verifyAll(String localPath, int... replicas) throws Exception {
        verifyHead(localPath, replicas);
        for (int replica : replicas) {
            verifyVisibleRevisions(localPath, replica);
        }
    }

    /**
     * The HEAD of all replicas must be same with the remote and there must be no staged files.
     */
    private void verifyHead(String localPath, int... replicas) throws Exception {
        awaitReplicated(replicas);
        final Map<String, String> expected = remoteFiles(remoteGit.getRepository().resolve("HEAD"), localPath);
        for (int replica : replicas) {
            final Map<String, String> actual = mirroredFiles(repo(replica), Revision.HEAD, localPath);
            assertThat(actual).as("replica %s", replica).isEqualTo(expected);
            assertThat(stagingExists(replica)).isFalse();
        }
        // Not only the mirrored files but also all files of all revisions must be same.
        final int head = repo(replicas[0]).normalizeNow(Revision.HEAD).major();
        for (int rev = 1; rev <= head; rev++) {
            final Map<String, String> first = allFiles(repo(replicas[0]), new Revision(rev));
            for (int replica : replicas) {
                assertThat(allFiles(repo(replica), new Revision(rev)))
                        .as("replica %s, revision %s", replica, rev).isEqualTo(first);
            }
        }
    }

    /**
     * Every revision ever visible must be exactly what the remote commit in its mirror state has, and each
     * remote commit must be published once.
     */
    private void verifyVisibleRevisions(String localPath, int replica) throws Exception {
        final String statePath = ("/".equals(localPath) ? "/" : localPath + '/') + "mirror_state.json";
        final Repository repo = repo(replica);
        final int head = repo.normalizeNow(Revision.HEAD).major();
        final Set<String> published = new HashSet<>();
        String last = null;
        for (int rev = 1; rev <= head; rev++) {
            final Entry<?> state = repo.getOrNull(new Revision(rev), statePath).join();
            final Map<String, String> actual = mirroredFiles(repo, new Revision(rev), localPath);
            if (state == null) {
                assertThat(actual).as("revision %s", rev).isEmpty();
                continue;
            }
            final String sha = ((JsonNode) state.content()).get("remoteRevision").asText();
            assertThat(actual).as("revision %s", rev)
                    .isEqualTo(remoteFiles(ObjectId.fromString(sha), localPath));
            if (!sha.equals(last)) {
                assertThat(published.add(sha)).as("published twice: %s", sha).isTrue();
                last = sha;
            }
        }
    }

    private static void awaitReplicated(int... replicas) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            final Set<Revision> heads = new HashSet<>();
            for (int replica : replicas) {
                heads.add(currentRepo(replica).normalizeNow(Revision.HEAD));
            }
            assertThat(heads).hasSize(1);
        });
    }

    private static Repository currentRepo(int replica) {
        return dogma(replica).projectManager().get("project" + projectCounter.get()).repos().get(REPO);
    }

    private Map<String, String> mirroredFiles(Repository repo, Revision revision, String localPath) {
        final Map<String, String> files = files(repo, revision, "/".equals(localPath) ? "/" : localPath + '/');
        files.keySet().removeIf(path -> path.endsWith("/mirror_state.json"));
        return files;
    }

    private static Map<String, String> allFiles(Repository repo, Revision revision) {
        return find(repo, revision, MirrorStaging.ALL_PATH_WITH_STAGING);
    }

    private static Map<String, String> files(Repository repo, Revision revision, String prefix) {
        return find(repo, revision, prefix + "**");
    }

    private static Map<String, String> find(Repository repo, Revision revision, String pathPattern) {
        final Map<String, String> files = new TreeMap<>();
        repo.find(revision, pathPattern).join().forEach((path, entry) -> {
            if (entry.type() != EntryType.DIRECTORY) {
                files.put(path, entry.rawContent());
            }
        });
        return files;
    }

    private Map<String, String> remoteFiles(ObjectId commitId, String localPath) throws Exception {
        final Map<String, String> files = new HashMap<>();
        try (RevWalk revWalk = new RevWalk(remoteGit.getRepository());
             TreeWalk treeWalk = new TreeWalk(remoteGit.getRepository())) {
            treeWalk.addTree(revWalk.parseCommit(commitId).getTree());
            treeWalk.setRecursive(true);
            while (treeWalk.next()) {
                String content = new String(
                        remoteGit.getRepository().open(treeWalk.getObjectId(0)).getBytes(), UTF_8);
                if (!content.isEmpty() && !content.endsWith("\n")) {
                    content += '\n';
                }
                files.put(("/".equals(localPath) ? "/" : localPath + '/') + treeWalk.getPathString(),
                          content);
            }
        }
        return files;
    }

    private boolean stagingExists(int replica) {
        return !repo(replica).find(Revision.HEAD, "/.mirror_staging/**").join().isEmpty();
    }

    // Cluster

    private static CentralDogma dogma(int replica) {
        return cluster.servers().get(replica).dogma();
    }

    private Repository repo(int replica) {
        return dogma(replica).projectManager().get(project).repos().get(REPO);
    }

    private static CommandExecutor executor(int replica) {
        try {
            final Method method = CentralDogma.class.getDeclaredMethod("executor");
            method.setAccessible(true);
            return (CommandExecutor) method.invoke(dogma(replica));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private void pushLocal(int replica, Change<?>... changes) {
        executor(replica).execute(Command.push(Author.SYSTEM, project, REPO, Revision.HEAD, "Local change", "",
                                               Markup.PLAINTEXT, changes)).join();
    }

    // Remote Git repository

    private void writeFiles(String dir, int numFiles, int size) throws Exception {
        for (int i = 0; i < numFiles; i++) {
            write(dir + '/' + i + ".txt", dir + i + Strings.repeat("x", size));
        }
    }

    private void write(String path, String content) throws Exception {
        final File file = new File(gitWorkTree, path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes(UTF_8));
    }

    private void remove(String path) throws Exception {
        final File file = new File(gitWorkTree, path);
        Files.deleteIfExists(file.toPath());
        final String[] siblings = file.getParentFile().list();
        if (siblings != null && siblings.length == 0 && !file.getParentFile().equals(gitWorkTree)) {
            Files.delete(file.getParentFile().toPath());
        }
    }

    private RevCommit commit(String message) throws Exception {
        remoteGit.add().addFilepattern(".").call();
        remoteGit.add().addFilepattern(".").setUpdate(true).call();
        return remoteGit.commit().setMessage(message).call();
    }
}
