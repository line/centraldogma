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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.internal.credential.AccessTokenCredential;
import com.linecorp.centraldogma.server.internal.credential.NoneCredential;
import com.linecorp.centraldogma.server.internal.storage.repository.RepositoryMetadataException;
import com.linecorp.centraldogma.server.storage.repository.MetaRepository;
import com.linecorp.centraldogma.testing.junit.CentralDogmaExtension;

class XdsCredentialsTest {

    @RegisterExtension
    static final CentralDogmaExtension dogma = new CentralDogmaExtension();

    @Test
    void keepsGroupCredentialsSeparateAndUpdatesExistingLookup() {
        final XdsCredentials credentials = new XdsCredentials();
        final String firstName = credentialName(INTERNAL_PROJECT_XDS, "first", "kube-credential");
        final String secondName = credentialName(INTERNAL_PROJECT_XDS, "second", "kube-credential");

        credentials.onUpdate(Map.of(credentialFile(firstName), entry(firstName, "first-token"),
                                    credentialFile(secondName), entry(secondName, "second-token")));
        assertThat(credentials.accessToken(firstName)).isEqualTo("first-token");
        assertThat(credentials.accessToken(secondName)).isEqualTo("second-token");

        // This is the same lookup that a running Kubernetes client keeps.
        final Supplier<String> tokenLookup = () -> credentials.accessToken(firstName);
        credentials.onUpdate(Map.of(credentialFile(firstName), entry(firstName, "updated-token"),
                                    credentialFile(secondName), entry(secondName, "second-token")));
        assertThat(tokenLookup.get()).isEqualTo("updated-token");
        assertThat(credentials.accessToken(secondName)).isEqualTo("second-token");
    }

    @Test
    void clearsAndRestoresCredential() {
        final XdsCredentials credentials = new XdsCredentials();
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        credentials.onUpdate(Map.of(credentialFile(name), entry(name, "old-token")));
        final Supplier<String> tokenLookup = () -> credentials.accessToken(name);

        credentials.onUpdate(Map.of());
        assertThat(tokenLookup.get()).isEmpty();

        credentials.onUpdate(Map.of(credentialFile(name), entry(name, "recreated-token")));
        assertThat(tokenLookup.get()).isEqualTo("recreated-token");
    }

    @Test
    void resolvesFileTokenOnEachLookup(@TempDir Path tempDir) throws IOException {
        final XdsCredentials credentials = new XdsCredentials();
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "file-credential");
        final String otherName = credentialName(INTERNAL_PROJECT_XDS, "my-group", "other-credential");
        final Path firstTokenFile = tempDir.resolve("first-token");
        final Path secondTokenFile = tempDir.resolve("second-token");
        Files.writeString(firstTokenFile, "first-token");
        Files.writeString(secondTokenFile, "second-token");
        final Entry<JsonNode> entry = entry(name, "file:" + firstTokenFile);

        credentials.onUpdate(Map.of(credentialFile(name), entry));
        assertThat(credentials.accessToken(name)).isEqualTo("first-token");

        Files.writeString(firstTokenFile, "changed-file-token");
        assertThat(credentials.accessToken(name)).isEqualTo("changed-file-token");

        credentials.onUpdate(Map.of(credentialFile(name), entry,
                                    credentialFile(otherName), entry(otherName, "other-token")));
        assertThat(credentials.accessToken(name)).isEqualTo("changed-file-token");

        credentials.onUpdate(Map.of(credentialFile(name), entry(name, "file:" + secondTokenFile),
                                    credentialFile(otherName), entry(otherName, "other-token")));
        assertThat(credentials.accessToken(name)).isEqualTo("second-token");
    }

    @Test
    void rejectsMalformedCredentialWithoutTreatingItAsMissing() {
        final XdsCredentials credentials = new XdsCredentials();
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        final String legacyName = credentialName(INTERNAL_PROJECT_XDS, "kube-credential");
        credentials.onUpdate(Map.of(credentialFile(name), entry(name, "old-token")));

        final Entry<JsonNode> invalid = Entry.ofJson(Revision.INIT, credentialFile(name),
                                                      Jackson.valueToTree("invalid"));
        credentials.onUpdate(Map.of(credentialFile(name), invalid,
                                    credentialFile(legacyName), entry(legacyName, "legacy-token")));

        assertThat(credentials.accessToken(name)).isEmpty();
        assertThatThrownBy(() -> credentials.credential(name).join())
                .hasCauseInstanceOf(RepositoryMetadataException.class);
        assertThat(credentials.accessToken(legacyName)).isEqualTo("legacy-token");

        credentials.onUpdate(Map.of(credentialFile(name), entry(name, "restored-token")));
        assertThat(credentials.accessToken(name)).isEqualTo("restored-token");
    }

    @Test
    void rejectsCredentialOfWrongType() {
        final XdsCredentials credentials = new XdsCredentials();
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        credentials.onUpdate(Map.of(credentialFile(name),
                                    Entry.ofJson(Revision.INIT, credentialFile(name),
                                                 Jackson.valueToTree(new NoneCredential(name)))));

        assertThatThrownBy(() -> credentials.credential(name).join())
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("credential must be an access token");
        assertThat(credentials.accessToken(name)).isEmpty();
    }

    @Test
    void loadsInitialSnapshotAndFollowsRepositoryEdits() {
        final MetaRepository metaRepository = dogma.projectManager().get(INTERNAL_PROJECT_XDS).metaRepo();
        final String name = credentialName(INTERNAL_PROJECT_XDS, "my-group", "kube-credential");
        final String legacyName = credentialName(INTERNAL_PROJECT_XDS, "legacy-credential");
        commit(metaRepository, name, "initial-token");
        commit(metaRepository, legacyName, "legacy-token");

        final XdsCredentials credentials = new XdsCredentials();
        metaRepository.addListener(credentials);
        credentials.initialized().join();
        assertThat(credentials.accessToken(name)).isEqualTo("initial-token");
        assertThat(credentials.accessToken(legacyName)).isEqualTo("legacy-token");

        commit(metaRepository, name, "updated-token");
        await().untilAsserted(() -> assertThat(credentials.accessToken(name)).isEqualTo("updated-token"));
    }

    private static Entry<JsonNode> entry(String name, String token) {
        return Entry.ofJson(Revision.INIT, credentialFile(name),
                            Jackson.valueToTree(new AccessTokenCredential(name, token)));
    }

    private static void commit(MetaRepository metaRepository, String name, String token) {
        metaRepository.commit(Revision.HEAD, 0, Author.DEFAULT, "Update Kubernetes credential",
                              List.of(Change.ofJsonUpsert(credentialFile(name), Jackson.valueToTree(
                                      new AccessTokenCredential(name, token))))).join();
    }
}
