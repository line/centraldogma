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
import static com.linecorp.centraldogma.server.internal.mirror.MirroringTestUtils.newMirror;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.RemoteRefUpdate.Status;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.server.mirror.MirrorResult;
import com.linecorp.centraldogma.server.mirror.MirrorStatus;
import com.linecorp.centraldogma.server.mirror.git.GitMirrorException;
import com.linecorp.centraldogma.server.storage.project.Project;

class AbstractGitMirrorPushTest {

    private static final String MASTER_REF = Constants.R_HEADS + Constants.MASTER;

    @TempDir
    Path tempDir;

    @Test
    void rejectedPushThrowsGitMirrorException() throws Exception {
        try (Repository cacheRepo = newBareRepository()) {
            final DefaultGitMirror mirror = newLocalToRemoteMirror();
            final GitWithAuth git = mockGit(cacheRepo,
                                            pushResult(MASTER_REF, Status.REJECTED_OTHER_REASON,
                                                       "branch creation rejected"));

            assertThatThrownBy(() -> mirror.mirrorLocalToRemote(git, 32, 1024, Instant.EPOCH))
                    .isInstanceOf(GitMirrorException.class)
                    .hasMessageContaining(MASTER_REF)
                    .hasMessageContaining(Status.REJECTED_OTHER_REASON.name())
                    .hasMessageContaining("branch creation rejected");
        }
    }

    @Test
    void missingRemoteRefUpdateThrowsGitMirrorException() throws Exception {
        try (Repository cacheRepo = newBareRepository()) {
            final DefaultGitMirror mirror = newLocalToRemoteMirror();
            final PushResult pushResult = mock(PushResult.class);
            when(pushResult.getRemoteUpdate(MASTER_REF)).thenReturn(null);
            final GitWithAuth git = mockGit(cacheRepo, pushResult);

            assertThatThrownBy(() -> mirror.mirrorLocalToRemote(git, 32, 1024, Instant.EPOCH))
                    .isInstanceOf(GitMirrorException.class)
                    .hasMessageContaining(MASTER_REF);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = { "OK", "UP_TO_DATE" })
    void acceptedPushReturnsSuccess(Status status) throws Exception {
        try (Repository cacheRepo = newBareRepository()) {
            final DefaultGitMirror mirror = newLocalToRemoteMirror();
            final GitWithAuth git = mockGit(cacheRepo, pushResult(MASTER_REF, status, null));

            final MirrorResult result = mirror.mirrorLocalToRemote(git, 32, 1024, Instant.EPOCH);
            assertThat(result.mirrorStatus()).isEqualTo(MirrorStatus.SUCCESS);
        }
    }

    private Repository newBareRepository() throws IOException {
        final Repository repository =
                new FileRepositoryBuilder().setGitDir(tempDir.resolve("cache.git").toFile()).setBare().build();
        repository.create(true);
        return repository;
    }

    private static DefaultGitMirror newLocalToRemoteMirror() {
        final com.linecorp.centraldogma.server.storage.repository.Repository localRepo =
                mock(com.linecorp.centraldogma.server.storage.repository.Repository.class);
        final Project project = mock(Project.class);
        when(project.name()).thenReturn("proj");
        when(localRepo.parent()).thenReturn(project);
        when(localRepo.name()).thenReturn("repo");

        final Revision head = new Revision(2);
        when(localRepo.normalizeNow(Revision.HEAD)).thenReturn(head);
        final Map<String, Entry<?>> entries = new HashMap<>();
        entries.put("/foo.txt", Entry.ofText(head, "/foo.txt", "hello\n"));
        when(localRepo.find(head, "/**")).thenReturn(CompletableFuture.completedFuture(entries));

        return newMirror("git+https://example.com/repo.git", EVERY_MINUTE, localRepo, DefaultGitMirror.class);
    }

    private static GitWithAuth mockGit(Repository cacheRepo, PushResult pushResult) throws Exception {
        final GitWithAuth git = mock(GitWithAuth.class);
        when(git.getRepository()).thenReturn(cacheRepo);

        final LsRemoteCommand lsRemote = mock(LsRemoteCommand.class, RETURNS_SELF);
        when(lsRemote.call()).thenReturn(Collections.emptyList());
        when(git.lsRemote()).thenReturn(lsRemote);

        final PushCommand push = mock(PushCommand.class, RETURNS_SELF);
        when(push.call()).thenReturn(Collections.singletonList(pushResult));
        when(git.push()).thenReturn(push);
        return git;
    }

    private static PushResult pushResult(String refName, Status status, @Nullable String message) {
        final RemoteRefUpdate update = mock(RemoteRefUpdate.class);
        when(update.getStatus()).thenReturn(status);
        if (message != null) {
            when(update.getMessage()).thenReturn(message);
        }
        final PushResult result = mock(PushResult.class);
        when(result.getRemoteUpdate(refName)).thenReturn(update);
        return result;
    }
}
