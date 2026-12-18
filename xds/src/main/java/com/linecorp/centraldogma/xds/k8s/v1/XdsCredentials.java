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

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.ImmutableMap;

import com.linecorp.centraldogma.common.Entry;
import com.linecorp.centraldogma.common.EntryNotFoundException;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.credential.Credential;
import com.linecorp.centraldogma.server.internal.credential.AccessTokenCredential;
import com.linecorp.centraldogma.server.internal.storage.repository.RepositoryMetadataException;
import com.linecorp.centraldogma.server.storage.repository.MetaRepository;
import com.linecorp.centraldogma.server.storage.repository.RepositoryListener;

/**
 * Maintains a snapshot of xDS credentials from the metadata repository.
 */
public final class XdsCredentials implements RepositoryListener {

    private static final Logger logger = LoggerFactory.getLogger(XdsCredentials.class);
    private final CountDownLatch initialized = new CountDownLatch(1);
    private volatile Snapshot snapshot = new Snapshot(null, ImmutableMap.of(), ImmutableMap.of());

    /**
     * Creates a new instance and waits for the initial credential snapshot from the specified repository.
     */
    public XdsCredentials(MetaRepository metaRepository) {
        metaRepository.addListener(this);
        try {
            if (!initialized.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for initial xDS credentials");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading xDS credentials", e);
        }
    }

    @Override
    public String pathPattern() {
        return "/credentials/*.json,/repos/*/credentials/*.json";
    }

    @Override
    public void onUpdate(Revision revision, Map<String, Entry<?>> entries) {
        final ImmutableMap.Builder<String, Credential> credentials = ImmutableMap.builder();
        final ImmutableMap.Builder<String, String> errors = ImmutableMap.builder();
        entries.forEach((path, entry) -> {
            final String name = "projects/" + INTERNAL_PROJECT_XDS +
                                path.substring(0, path.length() - ".json".length());
            try {
                final Credential credential = Jackson.treeToValue((JsonNode) entry.content(), Credential.class);
                credentials.put(name, credential);
            } catch (Exception e) {
                logger.warn("Skipping a malformed credential configuration. file: {}, exception: {}",
                            path, e.getClass().getSimpleName());
                errors.put(name, "failed to load the credential configuration. file: " + path);
            }
        });
        final Snapshot updated = new Snapshot(revision, credentials.build(), errors.build());
        synchronized (this) {
            final Revision currentRevision = snapshot.revision;
            if (currentRevision != null && revision.compareTo(currentRevision) <= 0) {
                return;
            }
            snapshot = updated;
        }
        initialized.countDown();
    }

    AccessTokenCredential accessToken(String name) {
        final Snapshot current = snapshot;
        final String error = current.errors.get(name);
        if (error != null) {
            throw new RepositoryMetadataException(error);
        }
        final Credential credential = current.credentials.get(name);
        if (credential == null) {
            throw new EntryNotFoundException("credential not found: " + name);
        }
        if (!(credential instanceof AccessTokenCredential)) {
            throw new IllegalArgumentException("credential must be an access token: " +
                                               credential.withoutSecret());
        }
        return (AccessTokenCredential) credential;
    }

    private static final class Snapshot {

        @Nullable
        private final Revision revision;
        private final Map<String, Credential> credentials;
        private final Map<String, String> errors;

        Snapshot(@Nullable Revision revision, Map<String, Credential> credentials, Map<String, String> errors) {
            this.revision = revision;
            this.credentials = credentials;
            this.errors = errors;
        }
    }
}
