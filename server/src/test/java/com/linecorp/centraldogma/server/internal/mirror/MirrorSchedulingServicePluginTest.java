/*
 * Copyright 2024 LINE Corporation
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
package com.linecorp.centraldogma.server.internal.mirror;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.CentralDogmaConfig;
import com.linecorp.centraldogma.server.mirror.MirroringServicePluginConfig;

class MirrorSchedulingServicePluginTest {

    @Test
    void pluginConfig() throws Exception {
        final CentralDogmaConfig centralDogmaConfig =
                CentralDogmaConfig.load("{\n" +
                                        "  \"dataDir\": \"./data\",\n" +
                                        "  \"ports\": [\n" +
                                        "    {\n" +
                                        "      \"localAddress\": {\n" +
                                        "        \"host\": \"*\",\n" +
                                        "        \"port\": 36462\n" +
                                        "      },\n" +
                                        "      \"protocols\": [\n" +
                                        "        \"https\",\n" +
                                        "        \"http\",\n" +
                                        "        \"proxy\"\n" +
                                        "      ]\n" +
                                        "    }\n" +
                                        "  ],\n" +
                                        "  \"pluginConfigs\": [" +
                                        "    {\n" +
                                        "      \"type\": \"com.linecorp.centraldogma.server.mirror." +
                                                                "MirroringServicePluginConfig\",\n" +
                                        "      \"numMirroringThreads\": 1" +
                                        "    }" +
                                        "  ]\n" +
                                        '}');
        final MirroringServicePluginConfig mirroringServicePluginConfig =
                (MirroringServicePluginConfig) centralDogmaConfig.pluginConfigMap()
                                                                 .get(MirroringServicePluginConfig.class);
        assertThat(mirroringServicePluginConfig).isNotNull();
        assertThat(mirroringServicePluginConfig.enabled()).isTrue();
        assertThat(mirroringServicePluginConfig.numMirroringThreads()).isOne();
        assertThat(mirroringServicePluginConfig.maxNumFilesPerMirror())
                .isEqualTo(MirroringServicePluginConfig.INSTANCE.maxNumFilesPerMirror());
        assertThat(mirroringServicePluginConfig.maxNumBytesPerMirror())
                .isEqualTo(MirroringServicePluginConfig.INSTANCE.maxNumBytesPerMirror());
        assertThat(mirroringServicePluginConfig.stagedMirroringEnabled()).isFalse();
    }

    @Test
    void stagedMirroring() throws Exception {
        final MirroringServicePluginConfig config = Jackson.readValue(
                "{ \"stagedMirroringEnabled\": true, \"maxNumFilesPerStagedMirror\": 10000 }",
                MirroringServicePluginConfig.class);
        assertThat(config.stagedMirroringEnabled()).isTrue();
        assertThat(config.maxNumFilesPerStagedMirror()).isEqualTo(10000);
        assertThat(config.maxNumBytesPerStagedMirror()).isEqualTo(256 * 1048576);

        // The default values are raised with the limits of a single commit.
        final MirroringServicePluginConfig raised = new MirroringServicePluginConfig(
                true, null, 100000, 512L * 1048576, false, null, true, null, null);
        assertThat(raised.maxNumFilesPerStagedMirror()).isEqualTo(100000);
        assertThat(raised.maxNumBytesPerStagedMirror()).isEqualTo(512L * 1048576);

        assertThatThrownBy(() -> new MirroringServicePluginConfig(true, null, 100, null, false, null,
                                                                  true, 99, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxNumFilesPerStagedMirror: 99");
        // Validated even if the staged mirroring is disabled.
        assertThatThrownBy(() -> new MirroringServicePluginConfig(true, null, null, null, false, null,
                                                                  false, null, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxNumBytesPerStagedMirror: 0 (expected: > 0)");
    }
}
