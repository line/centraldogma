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
package com.linecorp.centraldogma.server.internal.replication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.io.File;

import org.apache.curator.framework.recipes.leader.LeaderSelector;
import org.apache.curator.framework.recipes.leader.Participant;
import org.apache.curator.framework.state.ConnectionState;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.common.metric.MoreMeters;
import com.linecorp.centraldogma.server.ZooKeeperReplicationConfig;
import com.linecorp.centraldogma.server.ZooKeeperServerConfig;
import com.linecorp.centraldogma.server.command.CommandExecutor;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ZooKeeperCommandExecutorLeaderIdTest {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void staleLeaderIdIsDiscardedAfterDisconnection(boolean zoneLeader, @TempDir File dataDir)
            throws Exception {
        final ZooKeeperReplicationConfig cfg = new ZooKeeperReplicationConfig(
                1, ImmutableMap.of(1, new ZooKeeperServerConfig("127.0.0.1", 1, 1, 1,
                                                                /* groupId */ null, /* weight */ 1)),
                "test-secret-for-replication-0123456789abcdef");
        final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        // Not started, so no lookup runs in the background.
        final ZooKeeperCommandExecutor executor = new ZooKeeperCommandExecutor(
                cfg, dataDir, mock(CommandExecutor.class), meterRegistry, "zone-a",
                null, null, unused -> {}, null);
        final String gaugeName = zoneLeader ? "replica.zone.leader.id#value{zone=zone-a}"
                                            : "replica.leader.id#value";
        final LeaderSelector selector = mock(LeaderSelector.class);

        executor.onConnectionStateChanged(ConnectionState.CONNECTED);
        doReturn(new Participant("1", true)).when(selector).getLeader();
        executor.updateLeaderId(selector, zoneLeader, "leader");
        assertThat(MoreMeters.measureAll(meterRegistry)).containsEntry(gaugeName, 1.0);

        // A lookup which started before the disconnection returns after the reconnection.
        doAnswer(invocation -> {
            executor.onConnectionStateChanged(ConnectionState.SUSPENDED);
            executor.onConnectionStateChanged(ConnectionState.RECONNECTED);
            return new Participant("1", true);
        }).when(selector).getLeader();
        executor.updateLeaderId(selector, zoneLeader, "leader");
        assertThat(MoreMeters.measureAll(meterRegistry)).containsEntry(gaugeName, -1.0);

        // A lookup which started before the disconnection returns while still disconnected.
        doAnswer(invocation -> {
            executor.onConnectionStateChanged(ConnectionState.SUSPENDED);
            return new Participant("1", true);
        }).when(selector).getLeader();
        executor.updateLeaderId(selector, zoneLeader, "leader");
        executor.onConnectionStateChanged(ConnectionState.RECONNECTED);
        assertThat(MoreMeters.measureAll(meterRegistry)).containsEntry(gaugeName, -1.0);

        // A lookup which started after the reconnection is published.
        doReturn(new Participant("2", true)).when(selector).getLeader();
        executor.updateLeaderId(selector, zoneLeader, "leader");
        assertThat(MoreMeters.measureAll(meterRegistry)).containsEntry(gaugeName, 2.0);
    }
}
