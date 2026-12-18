/*
 * Copyright 2026 LINE Corporation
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
package com.linecorp.centraldogma.xds.k8s.v1;

import static com.linecorp.centraldogma.internal.CredentialUtil.credentialFile;
import static com.linecorp.centraldogma.internal.CredentialUtil.credentialName;
import static com.linecorp.centraldogma.server.internal.storage.InternalProjectConstants.INTERNAL_PROJECT_XDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryNotFoundException;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.internal.credential.AccessTokenCredential;
import com.linecorp.centraldogma.server.internal.credential.NoneCredential;
import com.linecorp.centraldogma.server.internal.storage.repository.RepositoryMetadataException;
import com.linecorp.centraldogma.server.storage.repository.MetaRepository;
import com.linecorp.centraldogma.testing.junit.CentralDogmaExtension;

import io.fabric8.kubernetes.client.OAuthTokenProvider;

class XdsCredentialsTest {

    @RegisterExtension
    static final CentralDogmaExtension dogma = new CentralDogmaExtension();

    private MetaRepository metaRepository;
    private XdsCredentials credentials;

    @BeforeEach
    void setUp() {
        metaRepository = dogma.projectManager().get(INTERNAL_PROJECT_XDS).metaRepo();
        for (String path : metaRepository.find(
                Revision.HEAD, "/credentials/*.json,/repos/*/credentials/*.json").join().keySet()) {
            commit(Change.ofRemoval(path));
        }
        credentials = new XdsCredentials(metaRepository);
    }

    @Test
    void ignoresDelayedSnapshotsIncludingEmptySnapshots() {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "ordered-credential");
        final Revision oldRevision = putToken(name, "old-token");
        final Map<String, Entry<?>> oldEntries = snapshot(oldRevision);
        final Revision newRevision = putToken(name, "new-token");
        final Map<String, Entry<?>> newEntries = snapshot(newRevision);
        assertToken(name, "new-token");

        credentials.onUpdate(oldRevision, oldEntries);
        assertThat(credentials.accessToken(name).accessToken()).isEqualTo("new-token");

        final Revision removalRevision = commit(Change.ofRemoval(credentialFile(name)));
        final Map<String, Entry<?>> emptyEntries = snapshot(removalRevision);
        assertThat(emptyEntries).isEmpty();
        assertMissing(name);

        credentials.onUpdate(newRevision, newEntries);
        assertThatThrownBy(() -> credentials.accessToken(name)).isInstanceOf(EntryNotFoundException.class);

        putToken(name, "recreated-token");
        assertToken(name, "recreated-token");
        credentials.onUpdate(removalRevision, emptyEntries);
        credentials.onUpdate(oldRevision, oldEntries);
        assertThat(credentials.accessToken(name).accessToken()).isEqualTo("recreated-token");
    }

    @Test
    void keepsGroupCredentialsSeparateAndUpdatesExistingLookup() {
        final String firstName = credentialName(INTERNAL_PROJECT_XDS, "first", "kube-credential");
        final String secondName = credentialName(INTERNAL_PROJECT_XDS, "second", "kube-credential");
        putToken(firstName, "first-token");
        putToken(secondName, "second-token");
        assertToken(firstName, "first-token");
        assertToken(secondName, "second-token");

        final Supplier<String> tokenLookup = () -> credentials.accessToken(firstName).accessToken();
        putToken(firstName, "updated-token");
        await().untilAsserted(() -> assertThat(tokenLookup.get()).isEqualTo("updated-token"));
        assertToken(secondName, "second-token");
    }

    @Test
    void clearsAndRestoresCredential() {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        putToken(name, "old-token");
        assertToken(name, "old-token");
        final Supplier<String> tokenLookup = () -> credentials.accessToken(name).accessToken();

        commit(Change.ofRemoval(credentialFile(name)));
        assertMissing(name);
        putToken(name, "recreated-token");
        await().untilAsserted(() -> assertThat(tokenLookup.get()).isEqualTo("recreated-token"));
    }

    @Test
    void providerResolvesCredentialScopeOnEachLookup() {
        final String credentialId = "shared-credential";
        final String groupName = credentialName(INTERNAL_PROJECT_XDS, "my-group", credentialId);
        final String projectName = credentialName(INTERNAL_PROJECT_XDS, credentialId);
        putToken(projectName, "project-token");
        assertToken(projectName, "project-token");
        final Kubeconfig kubeconfig = Kubeconfig.newBuilder()
                                               .setControlPlaneUrl("https://localhost")
                                               .setCredentialId(credentialId)
                                               .build();
        final OAuthTokenProvider provider =
                XdsKubernetesService.toConfig(kubeconfig, "my-group", "test", credentials)
                                    .getOauthTokenProvider();
        assertThat(provider.getToken()).isEqualTo("project-token");

        putToken(groupName, "group-token");
        await().untilAsserted(() -> assertThat(provider.getToken()).isEqualTo("group-token"));
        putToken(groupName, "updated-group-token");
        await().untilAsserted(() -> assertThat(provider.getToken()).isEqualTo("updated-group-token"));

        // An existing invalid group credential must not fall back to the project credential.
        commit(Change.ofJsonUpsert(credentialFile(groupName),
                                  Jackson.valueToTree(new NoneCredential(groupName))));
        await().untilAsserted(() -> assertThat(provider.getToken()).isEmpty());
        commit(Change.ofJsonUpsert(credentialFile(groupName), Jackson.valueToTree("invalid")));
        await().untilAsserted(() -> assertThat(provider.getToken()).isEmpty());

        commit(Change.ofRemoval(credentialFile(groupName)));
        await().untilAsserted(() -> assertThat(provider.getToken()).isEqualTo("project-token"));
        commit(Change.ofRemoval(credentialFile(projectName)));
        await().untilAsserted(() -> assertThat(provider.getToken()).isEmpty());
        putToken(groupName, "recreated-group-token");
        await().untilAsserted(() -> assertThat(provider.getToken()).isEqualTo("recreated-group-token"));
    }

    @Test
    void resolvesFileTokenOnEachLookup(@TempDir Path tempDir) throws IOException {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "file-credential");
        final String otherName = credentialName(INTERNAL_PROJECT_XDS, "my-group", "other-credential");
        final Path firstTokenFile = tempDir.resolve("first-token");
        final Path secondTokenFile = tempDir.resolve("second-token");
        Files.writeString(firstTokenFile, "first-token");
        Files.writeString(secondTokenFile, "second-token");
        putToken(name, "file:" + firstTokenFile);
        assertToken(name, "first-token");

        Files.writeString(firstTokenFile, "changed-file-token");
        assertThat(credentials.accessToken(name).accessToken()).isEqualTo("changed-file-token");
        putToken(otherName, "other-token");
        assertToken(otherName, "other-token");
        assertThat(credentials.accessToken(name).accessToken()).isEqualTo("changed-file-token");
        putToken(name, "file:" + secondTokenFile);
        assertToken(name, "second-token");
    }

    @Test
    void rejectsMalformedCredentialWithoutTreatingItAsMissing() {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        final String legacyName = credentialName(INTERNAL_PROJECT_XDS, "kube-credential");
        putToken(name, "old-token");
        putToken(legacyName, "legacy-token");
        commit(Change.ofJsonUpsert(credentialFile(name), Jackson.valueToTree("invalid")));
        await().untilAsserted(() -> assertThatThrownBy(() -> credentials.accessToken(name))
                .isInstanceOf(RepositoryMetadataException.class));
        assertToken(legacyName, "legacy-token");
        putToken(name, "restored-token");
        assertToken(name, "restored-token");
    }

    @Test
    void rejectsCredentialOfWrongType() {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        commit(Change.ofJsonUpsert(credentialFile(name), Jackson.valueToTree(new NoneCredential(name))));
        await().untilAsserted(() -> assertThatThrownBy(() -> credentials.accessToken(name))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("credential must be an access token"));
    }

    @Test
    void loadsInitialSnapshotAndFollowsRepositoryEdits() {
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        final String legacyName = credentialName(INTERNAL_PROJECT_XDS, "legacy-credential");
        putToken(name, "initial-token");
        putToken(legacyName, "legacy-token");

        final XdsCredentials loaded = new XdsCredentials(metaRepository);
        assertThat(loaded.accessToken(name).accessToken()).isEqualTo("initial-token");
        assertThat(loaded.accessToken(legacyName).accessToken()).isEqualTo("legacy-token");
        putToken(name, "updated-token");
        await().untilAsserted(() -> assertThat(loaded.accessToken(name).accessToken())
                .isEqualTo("updated-token"));
    }

    private Map<String, Entry<?>> snapshot(Revision revision) {
        return metaRepository.find(revision, credentials.pathPattern()).join();
    }

    private void assertToken(String name, String expected) {
        await().untilAsserted(() -> assertThat(credentials.accessToken(name).accessToken())
                .isEqualTo(expected));
    }

    private void assertMissing(String name) {
        await().untilAsserted(() -> assertThatThrownBy(() -> credentials.accessToken(name))
                .isInstanceOf(EntryNotFoundException.class));
    }

    private Revision putToken(String name, String token) {
        return commit(Change.ofJsonUpsert(credentialFile(name),
                                         Jackson.valueToTree(new AccessTokenCredential(name, token))));
    }

    private Revision commit(Change<?>... changes) {
        return metaRepository.commit(Revision.HEAD, 0, Author.DEFAULT, "Update Kubernetes credential", changes)
                             .join().revision();
    }
}
