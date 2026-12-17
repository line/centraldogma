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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.linecorp.centraldogma.server.metadata;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonProperty;

import com.linecorp.centraldogma.common.ProjectRole;
import com.linecorp.centraldogma.common.RepositoryRole;

/**
 * An application identity and its roles in visible projects and repositories.
 */
public final class AppIdentityDetails {
    private final AppIdentity identity;
    private final Map<String, ProjectRole> projects;
    private final Map<String, Map<String, RepositoryRole>> repositories;

    AppIdentityDetails(AppIdentity identity, Map<String, ProjectRole> projects,
                       Map<String, Map<String, RepositoryRole>> repositories) {
        this.identity = identity instanceof Token ? ((Token) identity).withoutSecret() : identity;
        this.projects = projects;
        this.repositories = repositories;
    }

    /**
     * Returns the application identity with the token secret removed.
     */
    @JsonProperty
    public AppIdentity identity() {
        return identity;
    }

    /**
     * Returns the identity's project roles keyed by project name.
     */
    @JsonProperty
    public Map<String, ProjectRole> projects() {
        return projects;
    }

    /**
     * Returns the identity's direct repository roles grouped by project name.
     */
    @JsonProperty
    public Map<String, Map<String, RepositoryRole>> repositories() {
        return repositories;
    }
}
