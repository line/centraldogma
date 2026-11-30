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

package com.linecorp.centraldogma.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.node.ObjectNode;

import com.linecorp.centraldogma.internal.Jackson;

class GitHttpEncodingConfigTest {

    private static final String BASE_CONFIG =
            "{\"dataDir\":\"./data\",\"ports\":[{\"localAddress\":{\"host\":\"*\",\"port\":36462}," +
            "\"protocols\":[\"http\"]}]}";

    @TempDir
    File dataDir;

    @Test
    void disabledByDefault() throws Exception {
        assertThat(Jackson.readValue(BASE_CONFIG, CentralDogmaConfig.class).gitHttpEncodings()).isEmpty();
        try (CentralDogma dogma = new CentralDogmaBuilder(dataDir).build()) {
            assertThat(dogma.config().gitHttpEncodings()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "null", "[]", "[\"GZIP\",\"gzip\",\"deflate\"]" })
    void jsonConfiguration(String encodings) throws Exception {
        final ObjectNode json = (ObjectNode) Jackson.readTree(BASE_CONFIG);
        json.set("gitHttpEncodings", Jackson.readTree(encodings));
        final CentralDogmaConfig config = Jackson.readValue(json.toString(), CentralDogmaConfig.class);
        if (encodings.startsWith("[\"")) {
            assertThat(config.gitHttpEncodings()).containsExactly("gzip", "deflate");
        } else {
            assertThat(config.gitHttpEncodings()).isEmpty();
        }
        assertThat(Jackson.readValue(Jackson.writeValueAsString(config), CentralDogmaConfig.class)
                          .gitHttpEncodings()).isEqualTo(config.gitHttpEncodings());
    }

    @Test
    void builderCopiesAndReplacesEncodings() throws Exception {
        final List<String> encodings = new ArrayList<>(Arrays.asList("GZIP", "gzip", "deflate"));
        final CentralDogmaBuilder builder = new CentralDogmaBuilder(dataDir).gitHttpEncodings(encodings);
        encodings.clear();
        try (CentralDogma dogma = builder.build()) {
            assertThat(dogma.config().gitHttpEncodings()).containsExactly("gzip", "deflate");
            assertThatThrownBy(() -> dogma.config().gitHttpEncodings().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(Jackson.readValue(Jackson.writeValueAsString(dogma.config()), CentralDogmaConfig.class)
                              .gitHttpEncodings()).containsExactly("gzip", "deflate");
        }
        try (CentralDogma dogma = builder.gitHttpEncodings("gzip").build()) {
            assertThat(dogma.config().gitHttpEncodings()).containsExactly("gzip");
        }
        try (CentralDogma dogma = builder.gitHttpEncodings().build()) {
            assertThat(dogma.config().gitHttpEncodings()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "unknown", "", "identity", " gzip" })
    void rejectsUnsupportedEncodings(String encoding) throws Exception {
        assertThatThrownBy(() -> new CentralDogmaBuilder(dataDir).gitHttpEncodings(encoding))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gitHttpEncodings");
        final ObjectNode json = (ObjectNode) Jackson.readTree(BASE_CONFIG);
        json.putArray("gitHttpEncodings").add(encoding);
        assertThatThrownBy(() -> Jackson.readValue(json.toString(), CentralDogmaConfig.class))
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gitHttpEncodings");
    }

    @Test
    void rejectsNullElements() throws Exception {
        assertThatThrownBy(() -> new CentralDogmaBuilder(dataDir).gitHttpEncodings("gzip", null))
                .isInstanceOf(NullPointerException.class);
        final ObjectNode json = (ObjectNode) Jackson.readTree(BASE_CONFIG);
        json.putArray("gitHttpEncodings").addNull();
        assertThatThrownBy(() -> Jackson.readValue(json.toString(), CentralDogmaConfig.class))
                .hasCauseInstanceOf(NullPointerException.class);
    }
}
