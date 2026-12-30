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
package com.linecorp.centraldogma.it.mirror.git;

import static com.linecorp.centraldogma.internal.CredentialUtil.credentialFile;
import static com.linecorp.centraldogma.internal.CredentialUtil.credentialName;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.nio.file.Files;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.MirrorException;
import com.linecorp.centraldogma.common.PathPattern;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.server.CentralDogmaBuilder;
import com.linecorp.centraldogma.server.mirror.MirroringServicePluginConfig;
import com.linecorp.centraldogma.server.storage.project.Project;
import com.linecorp.centraldogma.testing.internal.TestUtil;
import com.linecorp.centraldogma.testing.junit.CentralDogmaExtension;

/**
 * Makes sure that the properties for the staged mirroring are applied to both scheduled and manual mirroring.
 */
class StagedMirrorTest {

    private static final String REPO_FOO = "foo";
    private static final int MAX_NUM_FILES = 4;
    private static final int MAX_NUM_STAGED_FILES = 16;

    @RegisterExtension
    static final CentralDogmaExtension dogma = new CentralDogmaExtension() {
        @Override
        protected void configure(CentralDogmaBuilder builder) {
            builder.pluginConfigs(new MirroringServicePluginConfig(
                    true, 1, MAX_NUM_FILES, null, false, null, true, MAX_NUM_STAGED_FILES, null));
        }
    };

    @RegisterExtension
    final TemporaryGitRepoExtension git = new TemporaryGitRepoExtension() {
        @Override
        protected boolean runForEachTest() {
            return true;
        }
    };

    private String projName;

    @BeforeEach
    void setUp(TestInfo testInfo) {
        projName = TestUtil.normalizedDisplayName(testInfo);
        dogma.client().createProject(projName).join();
        dogma.client().createRepository(projName, REPO_FOO).join();

        final String credentialName = credentialName(projName, "none");
        final String gitUri = "git+file://" + git.gitWorkTree().getAbsolutePath() + "/.git";
        dogma.client().forRepo(projName, Project.REPO_DOGMA)
             .commit("Add a mirror",
                     Change.ofJsonUpsert(credentialFile(credentialName),
                                         "{ \"type\": \"NONE\", \"name\": \"" + credentialName + "\" }"),
                     Change.ofJsonUpsert("/repos/" + REPO_FOO + "/mirrors/foo.json",
                                         '{' +
                                         "  \"id\": \"foo\"," +
                                         "  \"enabled\": true," +
                                         "  \"direction\": \"REMOTE_TO_LOCAL\"," +
                                         "  \"localRepo\": \"" + REPO_FOO + "\"," +
                                         "  \"localPath\": \"/\"," +
                                         "  \"remoteUri\": \"" + gitUri + "\"," +
                                         "  \"schedule\": \"0 0 0 1 1 ? 2099\"," +
                                         "  \"credentialName\": \"" + credentialName + "\"" +
                                         '}'))
             .push().join();
    }

    @Test
    void scheduled() throws Exception {
        addFiles("a", MAX_NUM_STAGED_FILES);
        dogma.mirroringService().mirror().join();
        assertMirrored(MAX_NUM_STAGED_FILES);

        addFiles("b", MAX_NUM_STAGED_FILES + 1);
        assertThatThrownBy(() -> dogma.mirroringService().mirror().join())
                .hasCauseInstanceOf(MirrorException.class)
                .hasMessageContaining("contains more than " + MAX_NUM_STAGED_FILES + " files");
        assertMirrored(MAX_NUM_STAGED_FILES);
        removeMirror();
    }

    @Test
    void manual() throws Exception {
        addFiles("a", MAX_NUM_STAGED_FILES);
        final AggregatedHttpResponse response =
                dogma.blockingHttpClient().prepare()
                     .post("/api/v1/projects/{proj}/repos/{repo}/mirrors/{mirrorId}/run")
                     .pathParam("proj", projName)
                     .pathParam("repo", REPO_FOO)
                     .pathParam("mirrorId", "foo")
                     .execute();
        assertThat(response.status()).as(response.contentUtf8()).isEqualTo(HttpStatus.OK);
        assertMirrored(MAX_NUM_STAGED_FILES);
        removeMirror();
    }

    private void addFiles(String dir, int numFiles) throws Exception {
        for (int i = 0; i < numFiles; i++) {
            final File file = new File(git.gitWorkTree(), dir + '/' + i + ".txt");
            file.getParentFile().mkdirs();
            Files.write(file.toPath(), Integer.toString(i).getBytes(UTF_8));
        }
        git.git().add().addFilepattern(dir).call();
        git.git().commit().setMessage("Add " + dir).call();
    }

    private void assertMirrored(int numFiles) {
        assertThat(dogma.client().getFiles(projName, REPO_FOO, Revision.HEAD, PathPattern.of("*.txt")).join())
                .hasSize(numFiles);
        assertThat(dogma.client().getFiles(projName, REPO_FOO, Revision.HEAD,
                                           PathPattern.of("/.mirror_staging/**")).join()).isEmpty();
    }

    // MirroringService runs the mirrors of all projects.
    private void removeMirror() {
        dogma.client().forRepo(projName, Project.REPO_DOGMA)
             .commit("Remove a mirror", Change.ofRemoval("/repos/" + REPO_FOO + "/mirrors/foo.json"))
             .push().join();
    }
}
