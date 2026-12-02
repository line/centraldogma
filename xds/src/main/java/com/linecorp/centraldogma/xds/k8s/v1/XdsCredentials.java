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

import static com.linecorp.centraldogma.server.internal.storage.InternalProjectConstants.INTERNAL_PROJECT_XDS;
import static java.util.Objects.requireNonNull;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.ImmutableMap;

import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryNotFoundException;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.internal.credential.AccessTokenCredential;
import com.linecorp.centraldogma.server.internal.storage.repository.RepositoryMetadataException;
import com.linecorp.centraldogma.server.storage.repository.RepositoryListener;

final class XdsCredentials implements RepositoryListener {

    private static final Logger logger = LoggerFactory.getLogger(XdsCredentials.class);
    private final CompletableFuture<Void> initialized = new CompletableFuture<>();
    private volatile Map<String, CredentialValue> credentials = ImmutableMap.of();

    @Override
    public String pathPattern() {
        return "/credentials/*.json,/repos/*/credentials/*.json";
    }

    @Override
    public void onUpdate(Map<String, Entry<?>> entries) {
        final ImmutableMap.Builder<String, CredentialValue> builder = ImmutableMap.builder();
        entries.forEach((path, entry) -> {
            final String name = "projects/" + INTERNAL_PROJECT_XDS +
                                path.substring(0, path.length() - ".json".length());
            try {
                final Credential credential = Jackson.treeToValue((JsonNode) entry.content(), Credential.class);
                final String accessToken = credential instanceof AccessTokenCredential ?
                                           ((AccessTokenCredential) credential).accessToken() : "";
                builder.put(name, new CredentialValue(credential, accessToken));
            } catch (Exception e) {
                logger.warn("Skipping a malformed credential configuration. file: {}, exception: {}",
                            path, e.getClass().getSimpleName());
                builder.put(name, new CredentialValue("failed to load the credential configuration. file: " +
                                                      path));
            }
        });
        credentials = builder.build();
        initialized.complete(null);
    }

    CompletableFuture<Void> initialized() {
        return initialized;
    }

    CompletableFuture<AccessTokenCredential> credential(String name) {
        final CredentialValue value = credentials.get(name);
        if (value == null) {
            return CompletableFuture.failedFuture(new EntryNotFoundException("credential not found: " + name));
        }
        if (value.errorMessage != null) {
            return CompletableFuture.failedFuture(new RepositoryMetadataException(value.errorMessage));
        }
        return CompletableFuture.completedFuture(requireNonNull(value.credential))
                                .thenApply(XdsCredentials::requireAccessToken);
    }

    static AccessTokenCredential requireAccessToken(Credential credential) {
        if (!(credential instanceof AccessTokenCredential)) {
            throw new IllegalArgumentException("credential must be an access token: " +
                                               credential.withoutSecret());
        }
        return (AccessTokenCredential) credential;
    }

    String accessToken(String name) {
        final CredentialValue value = credentials.get(name);
        // A removed or invalid credential must not keep supplying its previous token.
        return value != null ? value.accessToken : "";
    }

    private static final class CredentialValue {

        @Nullable
        private final Credential credential;
        private final String accessToken;
        @Nullable
        private final String errorMessage;

        CredentialValue(Credential credential, String accessToken) {
            this.credential = credential;
            this.accessToken = accessToken;
            errorMessage = null;
        }

        CredentialValue(String errorMessage) {
            credential = null;
            accessToken = "";
            this.errorMessage = errorMessage;
        }
    }
}
