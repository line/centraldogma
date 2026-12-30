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

import static com.linecorp.centraldogma.internal.HistoryConstants.UPSTREAM_TAG_PREFIX;
import static java.util.concurrent.ForkJoinPool.commonPool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Ref;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.MoreExecutors;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.Commit;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.Query;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.common.ShuttingDownException;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.internal.storage.repository.git.rocksdb.RocksDbRepository;
import com.linecorp.centraldogma.server.storage.encryption.EncryptionStorageManager;
import com.linecorp.centraldogma.server.storage.encryption.WrappedDekDetails;
import com.linecorp.centraldogma.server.storage.project.Project;
import com.linecorp.centraldogma.server.storage.repository.Repository;
import com.linecorp.centraldogma.server.storage.repository.RepositoryListener;

class FallbackToFileRepositoryTest {

    private static final String PROJECT_NAME = "testProject";
    private static final String REPO_NAME = "testRepo";

    @TempDir
    private File rootDir;

    private EncryptionStorageManager encryptionStorageManager;
    private GitRepositoryManager gitRepositoryManager;
    private Project project;

    @BeforeEach
    void setUp() {
        project = mock(Project.class);
        lenient().when(project.name()).thenReturn(PROJECT_NAME);

        encryptionStorageManager = EncryptionStorageManager.of(
                new File(rootDir, "rocksdb").toPath(), false, "kekId");
        gitRepositoryManager = new GitRepositoryManager(
                project, new File(rootDir, PROJECT_NAME), commonPool(),
                MoreExecutors.directExecutor(), null, encryptionStorageManager);
    }

    @AfterEach
    void tearDown() {
        if (gitRepositoryManager != null) {
            gitRepositoryManager.close(ShuttingDownException::new);
        }

        if (encryptionStorageManager != null) {
            encryptionStorageManager.close();
        }
    }

    @Test
    void fallbackRestoredContent() throws Exception {
        // Create a file-based repository and add some commits before migration.
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        assertThat(fileRepo.isEncrypted()).isFalse();

        fileRepo.commit(Revision.INIT, 0, Author.SYSTEM, "Add foo",
                        ImmutableList.of(Change.ofJsonUpsert("/foo.json", "{\"a\":\"b\"}"))).join();
        fileRepo.commit(new Revision(2), 0, Author.SYSTEM, "Add bar",
                        ImmutableList.of(Change.ofTextUpsert("/bar.txt", "hello"))).join();

        final Revision headBeforeMigration = fileRepo.normalizeNow(Revision.HEAD);
        assertThat(headBeforeMigration.major()).isEqualTo(3);

        // Migrate to encrypted.
        storeWdekAndMigrate(REPO_NAME);
        assertThat(gitRepositoryManager.get(REPO_NAME).isEncrypted()).isTrue();

        // Fall back to file-based. The original git files are still in repoDir
        // (migrateToEncryptedRepository preserves them), so fallback simply deletes
        // the placeholder and reopens the pre-migration file-based repository.
        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);

        final Repository restoredRepo = gitRepositoryManager.get(REPO_NAME);
        assertThat(restoredRepo.isEncrypted()).isFalse();
        assertThat(restoredRepo.jGitRepository()).isNotInstanceOf(RocksDbRepository.class);

        // The restored repo is at the pre-migration state.
        assertThat(restoredRepo.normalizeNow(Revision.HEAD)).isEqualTo(headBeforeMigration);

        final Entry<?> fooEntry = restoredRepo.get(Revision.HEAD, Query.ofJson("/foo.json")).join();
        final JsonNode fooJson = Jackson.readTree(fooEntry.contentAsText());
        assertThat(fooJson.get("a").asText()).isEqualTo("b");

        final Entry<?> barEntry = restoredRepo.get(Revision.HEAD, Query.ofText("/bar.txt")).join();
        assertThat(barEntry.contentAsText().trim()).isEqualTo("hello");
    }

    @Test
    void migrationPreservesPublishedUpstreamTags() throws Exception {
        final String upstreamCommitId = "0123456789abcdef0123456789abcdef01234567";
        final String refName = Constants.R_TAGS + UPSTREAM_TAG_PREFIX + upstreamCommitId;
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        fileRepo.commit(Revision.HEAD, 0, Author.SYSTEM, "Mirrored commit", "", Markup.PLAINTEXT,
                        ImmutableList.of(Change.ofTextUpsert("/value.txt", "value")), true,
                        upstreamCommitId, true).join();

        storeWdekAndMigrate(REPO_NAME);

        final Repository encryptedRepo = gitRepositoryManager.get(REPO_NAME);
        final org.eclipse.jgit.lib.Repository jGitRepository = encryptedRepo.jGitRepository();
        final Ref tag = jGitRepository.exactRef(refName);
        assertThat(tag).isNotNull();
        assertThat(tag.getObjectId()).isEqualTo(
                jGitRepository.resolve(Constants.R_HEADS + Constants.MASTER));
        assertThat(jGitRepository.getRefDatabase().getRefsByPrefix(Constants.R_TAGS))
                .extracting(Ref::getName)
                .containsExactly(refName);
    }

    @Test
    void migrationPreservesStagedFilesOfMirror() {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        final String stagedFile = "/.mirror_staging/foo/files/value.txt";
        fileRepo.commit(Revision.HEAD, 0, Author.SYSTEM, "Stage", "", Markup.PLAINTEXT,
                        ImmutableList.of(Change.ofTextUpsert(stagedFile, "value")), true).join();

        storeWdekAndMigrate(REPO_NAME);

        // The files can be published after the migration.
        final Repository encryptedRepo = gitRepositoryManager.get(REPO_NAME);
        assertThat(encryptedRepo.find(Revision.HEAD, stagedFile).join()).containsOnlyKeys(stagedFile);
        encryptedRepo.commit(Revision.HEAD, 0, Author.SYSTEM, "Publish", "", Markup.PLAINTEXT,
                             ImmutableList.of(Change.ofRename(stagedFile, "/value.txt")), true).join();
        assertThat(encryptedRepo.find(Revision.HEAD, "/**").join()).containsOnlyKeys("/value.txt");
    }

    @Test
    void migrationPreservesFileNamedAsStagingDirectory() {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        final String file = "/.mirror_staging";
        fileRepo.commit(Revision.HEAD, 0, Author.SYSTEM, "Add", "", Markup.PLAINTEXT,
                        ImmutableList.of(Change.ofTextUpsert(file, "value")), true).join();

        storeWdekAndMigrate(REPO_NAME);
        assertThat(gitRepositoryManager.get(REPO_NAME).find(Revision.HEAD, file).join())
                .containsOnlyKeys(file);
    }

    @Test
    void fallbackEncryptionDataCleanedUp() {
        gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);

        // Encryption data must exist before fallback.
        final Map<String, Map<String, byte[]>> dataBeforeFallback = encryptionStorageManager.getAllData();
        assertThat(dataBeforeFallback.get("wdek")).isNotEmpty();
        assertThat(dataBeforeFallback.get("encrypted_object")).isNotEmpty();

        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);

        // All encryption data for this repo is deleted after fallback.
        final Map<String, Map<String, byte[]>> dataAfterFallback = encryptionStorageManager.getAllData();
        assertThat(dataAfterFallback.get("wdek")).isEmpty();
        assertThat(dataAfterFallback.get("encryption_metadata")).isEmpty();
        assertThat(dataAfterFallback.get("encrypted_object_id")).isEmpty();
        assertThat(dataAfterFallback.get("encrypted_object")).isEmpty();
    }

    @Test
    void fallbackPlaceholderFileIsRemoved() {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        final File repoDir = fileRepo.repoDir();

        storeWdekAndMigrate(REPO_NAME);
        assertThat(Files.exists(Paths.get(repoDir.getPath(), ".encryption-repo-placeholder"))).isTrue();

        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);
        assertThat(Files.exists(Paths.get(repoDir.getPath(), ".encryption-repo-placeholder"))).isFalse();
    }

    @Test
    void fallbackRepoIsUsableAfterFallback() {
        // Migrate and fall back; then verify new commits can be pushed to the restored repo.
        gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);
        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);

        final Repository repo = gitRepositoryManager.get(REPO_NAME);
        assertThat(repo.isEncrypted()).isFalse();

        final Revision headBefore = repo.normalizeNow(Revision.HEAD);
        repo.commit(headBefore, 0, Author.SYSTEM, "Post-fallback commit",
                    ImmutableList.of(Change.ofTextUpsert("/new.txt", "world"))).join();

        assertThat(repo.normalizeNow(Revision.HEAD).major()).isEqualTo(headBefore.major() + 1);
        assertThat(repo.get(Revision.HEAD, Query.ofText("/new.txt")).join()
                       .contentAsText().trim()).isEqualTo("world");
    }

    @Test
    void fallbackPreservesPreMigrationCommitHistory() {
        // Commits added before migration are visible in the restored file-based repo.
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);

        fileRepo.commit(Revision.INIT, 0, Author.SYSTEM, "First commit",
                        ImmutableList.of(Change.ofTextUpsert("/first.txt", "first"))).join();
        fileRepo.commit(new Revision(2), 0, Author.SYSTEM, "Second commit",
                        ImmutableList.of(Change.ofTextUpsert("/second.txt", "second"))).join();
        fileRepo.commit(new Revision(3), 0, Author.SYSTEM, "Third commit",
                        ImmutableList.of(Change.ofTextUpsert("/third.txt", "third"))).join();

        storeWdekAndMigrate(REPO_NAME);
        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);

        final Repository restoredRepo = gitRepositoryManager.get(REPO_NAME);
        assertThat(restoredRepo.normalizeNow(Revision.HEAD).major()).isEqualTo(4);

        // history() returns commits in ascending order (oldest first).
        final List<Commit> history = restoredRepo.history(new Revision(2), Revision.HEAD, "/**").join();
        assertThat(history).hasSize(3);
        assertThat(history.get(0).summary()).isEqualTo("First commit");
        assertThat(history.get(1).summary()).isEqualTo("Second commit");
        assertThat(history.get(2).summary()).isEqualTo("Third commit");
    }

    @Test
    void fallbackRepoReloadsCorrectlyAfterManagerRestart() {
        // After fallback, a manager restart should load the repo as file-based (no placeholder).
        gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);
        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);
        gitRepositoryManager.close(() -> null);

        final GitRepositoryManager reloadedManager = new GitRepositoryManager(
                project, new File(rootDir, PROJECT_NAME), commonPool(),
                MoreExecutors.directExecutor(), null, encryptionStorageManager);

        final Repository reloadedRepo = reloadedManager.get(REPO_NAME);
        assertThat(reloadedRepo.isEncrypted()).isFalse();
        assertThat(reloadedRepo.jGitRepository()).isNotInstanceOf(RocksDbRepository.class);
        reloadedManager.close(ShuttingDownException::new);
    }

    @Test
    void fallbackPreservesOtherRepoEncryptionData() {
        // Falling back one repo must not affect another encrypted repo.
        final String otherRepo = "otherRepo";

        gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);

        final String wdek2 = encryptionStorageManager.generateWdek().join();
        encryptionStorageManager.storeWdek(
                new WrappedDekDetails(wdek2, 1, encryptionStorageManager.kekId(),
                                     PROJECT_NAME, otherRepo));
        gitRepositoryManager.create(otherRepo, 0, Author.SYSTEM, true);

        assertThat(gitRepositoryManager.get(REPO_NAME).isEncrypted()).isTrue();
        assertThat(gitRepositoryManager.get(otherRepo).isEncrypted()).isTrue();

        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);

        assertThat(gitRepositoryManager.get(REPO_NAME).isEncrypted()).isFalse();
        assertThat(gitRepositoryManager.get(otherRepo).isEncrypted()).isTrue();

        // Encryption data for otherRepo must still be present.
        final Map<String, Map<String, byte[]>> allData = encryptionStorageManager.getAllData();
        assertThat(allData.get("wdek")).isNotEmpty();
        assertThat(allData.get("encrypted_object")).isNotEmpty();
    }

    @Test
    void migrateDogmaRepository() throws Exception {
        // Create a repository named "dogma" (the internal project config repository)
        // and verify it can be migrated to an encrypted repository.
        final String dogmaRepoName = Project.REPO_DOGMA;
        final Repository dogmaRepo = gitRepositoryManager.create(dogmaRepoName, 0, Author.SYSTEM, false);
        assertThat(dogmaRepo.isEncrypted()).isFalse();

        // Add typical dogma repository content.
        dogmaRepo.commit(Revision.INIT, 0, Author.SYSTEM, "Add tokens",
                         ImmutableList.of(Change.ofJsonUpsert("/tokens.json",
                                                              "{\"appIds\":[],\"secrets\":[]}")))
                 .join();
        dogmaRepo.commit(new Revision(2), 0, Author.SYSTEM, "Add credentials",
                         ImmutableList.of(Change.ofJsonUpsert("/credentials.json",
                                                              "{\"credentials\":[]}")))
                 .join();

        final Revision headBeforeMigration = dogmaRepo.normalizeNow(Revision.HEAD);
        assertThat(headBeforeMigration.major()).isEqualTo(3);

        // Migrate the dogma repository to an encrypted repository.
        storeWdekAndMigrate(dogmaRepoName);

        final Repository encryptedDogmaRepo = gitRepositoryManager.get(dogmaRepoName);
        assertThat(encryptedDogmaRepo.isEncrypted()).isTrue();
        assertThat(encryptedDogmaRepo.normalizeNow(Revision.HEAD)).isEqualTo(headBeforeMigration);

        // Verify that the content is preserved after migration.
        final Entry<?> tokensEntry =
                encryptedDogmaRepo.get(Revision.HEAD, Query.ofJson("/tokens.json")).join();
        final JsonNode tokensJson = Jackson.readTree(tokensEntry.contentAsText());
        assertThat(tokensJson.has("appIds")).isTrue();

        final Entry<?> credentialsEntry =
                encryptedDogmaRepo.get(Revision.HEAD, Query.ofJson("/credentials.json")).join();
        final JsonNode credentialsJson = Jackson.readTree(credentialsEntry.contentAsText());
        assertThat(credentialsJson.has("credentials")).isTrue();

        // Verify that the commit history is preserved.
        final List<Commit> history =
                encryptedDogmaRepo.history(new Revision(2), Revision.HEAD, "/**").join();
        assertThat(history).hasSize(2);
        assertThat(history.get(0).summary()).isEqualTo("Add tokens");
        assertThat(history.get(1).summary()).isEqualTo("Add credentials");
    }

    @Test
    void migrateTransfersListeners() throws Exception {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        final BlockingQueue<String> updates = new LinkedBlockingQueue<>();
        fileRepo.addListener(RepositoryListener.of("/foo.json",
                                                   entries -> updates.add("updated")));

        // Commit before migration to verify listener works.
        fileRepo.commit(Revision.INIT, 0, Author.SYSTEM, "Add foo",
                        ImmutableList.of(Change.ofJsonUpsert("/foo.json", "{\"a\":\"b\"}"))).join();
        assertThat(updates.poll(5, TimeUnit.SECONDS)).isEqualTo("updated");

        // Migrate to encrypted.
        storeWdekAndMigrate(REPO_NAME);
        final Repository encryptedRepo = gitRepositoryManager.get(REPO_NAME);
        assertThat(encryptedRepo.isEncrypted()).isTrue();

        // Commit after migration and verify the listener still receives updates.
        encryptedRepo.commit(encryptedRepo.normalizeNow(Revision.HEAD), 0, Author.SYSTEM, "Update foo",
                             ImmutableList.of(Change.ofJsonUpsert("/foo.json", "{\"a\":\"c\"}"))).join();
        assertThat(updates.poll(5, TimeUnit.SECONDS)).isEqualTo("updated");
    }

    @Test
    void fallbackTransfersListeners() throws Exception {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);

        final Repository encryptedRepo = gitRepositoryManager.get(REPO_NAME);
        final BlockingQueue<String> updates = new LinkedBlockingQueue<>();
        encryptedRepo.addListener(RepositoryListener.of("/bar.json",
                                                        entries -> updates.add("updated")));

        encryptedRepo.commit(encryptedRepo.normalizeNow(Revision.HEAD), 0, Author.SYSTEM, "Add bar",
                             ImmutableList.of(Change.ofJsonUpsert("/bar.json", "{\"x\":1}"))).join();
        assertThat(updates.poll(5, TimeUnit.SECONDS)).isEqualTo("updated");

        // Fallback to file-based.
        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);
        final Repository restoredRepo = gitRepositoryManager.get(REPO_NAME);
        assertThat(restoredRepo.isEncrypted()).isFalse();

        // Commit after fallback and verify the listener still receives updates.
        restoredRepo.commit(restoredRepo.normalizeNow(Revision.HEAD), 0, Author.SYSTEM, "Update bar",
                            ImmutableList.of(Change.ofJsonUpsert("/bar.json", "{\"x\":2}"))).join();
        assertThat(updates.poll(5, TimeUnit.SECONDS)).isEqualTo("updated");
    }

    @Test
    void migrateInvokesPostMigrationCallback() {
        final Repository fileRepo = gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        final BlockingQueue<String> callbackResults = new LinkedBlockingQueue<>();
        gitRepositoryManager.setPostMigrationCallback((repoName, newRepo) -> {
            callbackResults.add(repoName + ":" + newRepo.isEncrypted());
        });

        storeWdekAndMigrate(REPO_NAME);
        assertThat(callbackResults.poll()).isEqualTo(REPO_NAME + ":true");
    }

    @Test
    void fallbackInvokesPostMigrationCallback() {
        gitRepositoryManager.create(REPO_NAME, 0, Author.SYSTEM, false);
        storeWdekAndMigrate(REPO_NAME);

        final BlockingQueue<String> callbackResults = new LinkedBlockingQueue<>();
        gitRepositoryManager.setPostMigrationCallback((repoName, newRepo) -> {
            callbackResults.add(repoName + ":" + newRepo.isEncrypted());
        });

        gitRepositoryManager.fallbackToFileRepository(REPO_NAME);
        assertThat(callbackResults.poll()).isEqualTo(REPO_NAME + ":false");
    }

    private void storeWdekAndMigrate(String repoName) {
        final String wdek = encryptionStorageManager.generateWdek().join();
        encryptionStorageManager.storeWdek(
                new WrappedDekDetails(wdek, 1, encryptionStorageManager.kekId(),
                                     PROJECT_NAME, repoName));
        gitRepositoryManager.migrateToEncryptedRepository(repoName);
    }
}
