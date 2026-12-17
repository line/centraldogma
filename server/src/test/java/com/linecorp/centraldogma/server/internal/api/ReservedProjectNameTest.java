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

package com.linecorp.centraldogma.server.internal.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.client.Clients;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.centraldogma.internal.CsrfToken;
import com.linecorp.centraldogma.internal.thrift.CentralDogmaException;
import com.linecorp.centraldogma.internal.thrift.CentralDogmaService;
import com.linecorp.centraldogma.internal.thrift.ErrorCode;
import com.linecorp.centraldogma.server.CentralDogmaBuilder;
import com.linecorp.centraldogma.testing.junit.CentralDogmaExtension;

class ReservedProjectNameTest {

    @RegisterExtension
    static final CentralDogmaExtension dogma = new CentralDogmaExtension() {
        @Override
        protected void configure(CentralDogmaBuilder builder) {
            builder.enableThriftService(true);
        }
    };

    @Test
    void restRejectsApiProjectName() {
        final AggregatedHttpResponse response = dogma.httpClient().prepare().post("/api/v1/projects")
                .contentJson(ImmutableMap.of("name", "api")).execute().aggregate().join();
        assertThat(response.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.contentUtf8()).contains("reserved", "api");
        assertThat(dogma.projectManager().exists("api")).isFalse();
    }

    @Test
    void thriftRejectsApiProjectName() {
        final CentralDogmaService.Iface client = Clients.builder(
                "tbinary+http://127.0.0.1:" + dogma.serverAddress().getPort() + "/cd/thrift/v1")
                .addHeader(HttpHeaderNames.AUTHORIZATION, "Bearer " + CsrfToken.ANONYMOUS)
                .build(CentralDogmaService.Iface.class);
        assertThatThrownBy(() -> client.createProject("api"))
                .isInstanceOfSatisfying(CentralDogmaException.class, cause -> {
                    assertThat(cause.getErrorCode()).isEqualTo(ErrorCode.BAD_REQUEST);
                    assertThat(cause.getMessage()).contains("reserved", "api");
                });
        assertThat(dogma.projectManager().exists("api")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = { "API", "api-test", "my-api" })
    void allowsOtherProjectNames(String name) {
        dogma.client().createProject(name).join();
        assertThat(dogma.client().listProjects().join()).contains(name);
    }

    @Test
    void allowsApiRepositoryName() {
        dogma.client().createProject("project").join();
        dogma.client().createRepository("project", "api").join();
        assertThat(dogma.client().listRepositories("project").join()).containsKey("api");
    }
}
