/*
 * Copyright 2020 LINE Corporation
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

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.javacrumbs.jsonunit.fluent.JsonFluentAssert.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.apache.curator.framework.recipes.leader.Participant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.common.CommonPools;
import com.linecorp.armeria.common.metric.MoreMeters;
import com.linecorp.centraldogma.common.Author;
import com.linecorp.centraldogma.common.Change;
import com.linecorp.centraldogma.common.EntryType;
import com.linecorp.centraldogma.common.LockAcquireTimeoutException;
import com.linecorp.centraldogma.common.Markup;
import com.linecorp.centraldogma.common.ReadOnlyException;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandType;
import com.linecorp.centraldogma.server.command.CommitResult;
import com.linecorp.centraldogma.server.command.ContentTransformer;
import com.linecorp.centraldogma.server.command.ForcePushCommand;
import com.linecorp.centraldogma.server.command.NormalizingPushCommand;
import com.linecorp.centraldogma.server.command.PushAsIsCommand;
import com.linecorp.centraldogma.server.command.TransformCommand;
import com.linecorp.centraldogma.server.management.ServerStatus;
import com.linecorp.centraldogma.testing.internal.FlakyTest;

@FlakyTest
class ZooKeeperCommandExecutorTest {

    private static final Logger logger = LoggerFactory.getLogger(ZooKeeperCommandExecutorTest.class);
    private static final Change<JsonNode> pushChange = Change.ofJsonUpsert("/foo.json", "{\"a\":\"b\"}");
    private static final Change<JsonNode> normalizedChange =
            Change.ofJsonPatch("/foo.json",
                               "[{\"op\":\"safeReplace\",\"path\":\"/a\",\"oldValue\":\"b\",\"value\":\"c\"}]");

    @Test
    @Timeout(30)
    void defaultMaximumLogCountDoesNotRejectWrites() throws Exception {
        try (Cluster cluster = Cluster.builder().numReplicas(1).logCounts(1, Integer.MAX_VALUE)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final ZooKeeperCommandExecutor executor = cluster.get(0).commandExecutor();
            executor.execute(Command.createProject(Author.SYSTEM, "first")).join();
            executor.execute(Command.createProject(Author.SYSTEM, "second")).join();
            executor.execute(Command.createProject(Author.SYSTEM, "third")).join();
            assertThat(executor.loadLog(2)).isNotNull();
        }
    }

    @Test
    @Timeout(60)
    void rejectsAtObservedThresholdBeforeDelegateExecution() throws Exception {
        try (Cluster cluster = Cluster.builder().numReplicas(1).logCounts(1, 2)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica replica = cluster.get(0);
            final ZooKeeperCommandExecutor executor = replica.commandExecutor();
            executor.execute(Command.createProject(Author.SYSTEM, "first")).join();
            executor.execute(Command.createProject(Author.SYSTEM, "second")).join();

            final Command<?> rejected = Command.createProject(Author.SYSTEM, "rejected");
            assertThatThrownBy(() -> executor.execute(rejected).join())
                    .hasCauseInstanceOf(ReplicationException.class)
                    .hasMessageContaining("observed count: 2");
            verify(replica.delegate(), times(0)).apply(eq(rejected));
            assertThat(executor.isWritable()).isTrue();
        }
    }

    @Test
    @Timeout(60)
    void concurrentIndependentPathsCanExceedThreshold() throws Exception {
        final CountDownLatch entered = new CountDownLatch(2);
        final CompletableFuture<Revision> release = new CompletableFuture<>();
        final Command<Revision> second = Command.push(null, Author.SYSTEM, "project", "second",
                                                      new Revision(1), "", "", Markup.PLAINTEXT,
                                                      ImmutableList.of());
        final Command<Revision> third = Command.push(null, Author.SYSTEM, "project", "third",
                                                     new Revision(1), "", "", Markup.PLAINTEXT,
                                                     ImmutableList.of());
        final Supplier<Function<Command<?>, CompletableFuture<?>>> delegateSupplier = () -> command -> {
            if (command.equals(second) || command.equals(third)) {
                entered.countDown();
                return release;
            }
            return completedFuture(null);
        };

        try (Cluster cluster = Cluster.builder().numReplicas(3).logCounts(1, 2).build(delegateSupplier)) {
            final ZooKeeperCommandExecutor first = cluster.get(0).commandExecutor();
            first.execute(Command.createProject(Author.SYSTEM, "first")).join();
            try {
                final CompletableFuture<Revision> secondResult = first.execute(second);
                final CompletableFuture<Revision> thirdResult = cluster.get(1).commandExecutor().execute(third);
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                release.complete(new Revision(2));
                secondResult.join();
                thirdResult.join();
                assertThat(first.loadLog(2)).isNotNull();
            } finally {
                release.complete(new Revision(2));
            }
        }
    }

    @Test
    @Timeout(30)
    void agedLogCleanupRestoresWriteCapacity() throws Exception {
        final Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L);
        try (Cluster cluster = Cluster.builder().numReplicas(1).logCounts(1, 2)
                                      .minLogAgeMillis(100)
                                      .clock(clock)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final ZooKeeperCommandExecutor executor = cluster.get(0).commandExecutor();
            executor.execute(Command.createProject(Author.SYSTEM, "first")).join();
            executor.execute(Command.createProject(Author.SYSTEM, "second")).join();
            assertThatThrownBy(() -> executor.execute(Command.createProject(Author.SYSTEM, "blocked")).join())
                    .hasCauseInstanceOf(ReplicationException.class);

            when(clock.millis()).thenReturn(101L);
            await().atMost(Duration.ofSeconds(10)).ignoreExceptions().untilAsserted(() -> {
                executor.execute(Command.createProject(Author.SYSTEM, "afterCleanup")).join();
            });
            assertThat(executor.isWritable()).isTrue();
        }
    }

    @Test
    void testLogWatch() throws Exception {
        // The 5th replica is used for ensuring the quorum.
        try (Cluster cluster = Cluster.of(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            final Replica replica1 = cluster.get(0);
            final Replica replica2 = cluster.get(1);
            final Replica replica3 = cluster.get(2);
            final Replica replica4 = cluster.get(3);
            replica4.commandExecutor().stop().join();

            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult2 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult2.command()).isEqualTo(command1);
            assertThat(commandResult2.result()).isNull();

            await().untilAsserted(() -> verify(replica1.delegate()).apply(eq(command1)));
            await().untilAsserted(() -> verify(replica2.delegate()).apply(eq(command1)));
            await().untilAsserted(() -> verify(replica3.delegate()).apply(eq(command1)));

            await().until(replica1::existsLocalRevision);
            await().until(replica2::existsLocalRevision);
            await().until(replica3::existsLocalRevision);

            assertThat(replica1.localRevision()).isEqualTo(0L);
            assertThat(replica2.localRevision()).isEqualTo(0L);
            assertThat(replica3.localRevision()).isEqualTo(0L);

            // Stop the 3rd replica and check if the 1st and 2nd replicas still replay the logs.
            replica3.commandExecutor().stop().join();

            final Command<?> command2 = Command.createProject(Author.SYSTEM, "foo");
            replica1.commandExecutor().execute(command2).join();
            await().untilAsserted(() -> verify(replica1.delegate()).apply(eq(command2)));
            await().untilAsserted(() -> verify(replica2.delegate()).apply(eq(command2)));
            await().untilAsserted(() -> verify(replica3.delegate(), times(0)).apply(eq(command2)));

            // Start the 3rd replica back again and check if it catches up.
            replica3.commandExecutor().start().join();
            verifyTwoIndependentCommands(replica3, command1, command2);

            // Start the 4th replica and check if it catches up even if it started from scratch.
            replica4.commandExecutor().start().join();
            verifyTwoIndependentCommands(replica4, command1, command2);
        }
    }

    /**
     * Verifies that the specified {@link Replica} received the specified two commands, regardless of their
     * order.
     */
    private static void verifyTwoIndependentCommands(Replica replica,
                                                     Command<?> command1,
                                                     Command<?> command2) {
        final AtomicReference<Command<?>> lastCommand = new AtomicReference<>();
        verify(replica.delegate(), timeout(TimeUnit.SECONDS.toMillis(2)).times(1)).apply(argThat(c -> {
            if (lastCommand.get() != null) {
                return c.equals(lastCommand.get());
            }

            if (c.equals(command1) || c.equals(command2)) {
                lastCommand.set(c);
                return true;
            }

            return false;
        }));

        final Command<?> expected = lastCommand.get().equals(command1) ? command2 : command1;
        verify(replica.delegate(), timeout(TimeUnit.SECONDS.toMillis(2)).times(1)).apply(argThat(c -> {
            return c.equals(expected);
        }));
    }

    /**
     * Tests if making commits simultaneously from multiple replicas does not make them go out of sync.
     *
     * <p>To test this, each replica keeps its own atomic integer counter that counts the number of commands
     * it executed. If N commits were made across the cluster, each replica's counter should be N if
     * replication worked as expected.
     *
     * <p>Additionally, to ensure the ordering of commits, on each commit executed, a replica will return
     * the counter value as the revision number of the commit.
     *
     * <p>If any of the commits executed previously from other replicas are not replayed before executing
     * a new commit, the revision number of the new commit will be smaller than expected.
     *
     * <p>For example, let's assume there are two replicas 'A' and 'B' and the replica A creates a new commit.
     * The new commit gets the revision number '1'.
     *
     * <p>If the replica B does not replay the commit from the replica A before creating a new commit,
     * the replica B's new commit will get the revision number '1', which means both replica A and B have two
     * different commits with the same revision.
     *
     * <p>If the replica B replays the commit from the replica A before creating a new commit, the replica B's
     * new commit will get the revision number '2', as expected.
     *
     * <p>As a result, all replicas will contain the same number of commits and their revision numbers must
     * increase by 1 from 1.
     */
    @Test
    void testRace() throws Exception {
        // Each replica has its own AtomicInteger which counts the number of commands
        // it executed/replayed so far.

        try (Cluster cluster = Cluster.of(() -> {
            final AtomicInteger counter = new AtomicInteger();
            return command -> completedFuture(new Revision(counter.incrementAndGet()));
        })) {
            final Command<Revision> command = Command.push(null, Author.SYSTEM, "foo", "bar",
                                                           new Revision(42), "", "", Markup.PLAINTEXT,
                                                           ImmutableList.of());
            final PushAsIsCommand asIsCommand = (PushAsIsCommand) command;

            final int COMMANDS_PER_REPLICA = 7;
            final List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (final Replica r : cluster) {
                futures.add(CompletableFuture.runAsync(() -> {
                    for (int j = 0; j < COMMANDS_PER_REPLICA; j++) {
                        try {
                            r.commandExecutor().execute(asIsCommand).join();
                        } catch (Exception e) {
                            throw new Error(e);
                        }
                    }
                }));
            }

            for (CompletableFuture<Void> f : futures) {
                f.get();
            }

            for (Replica r : cluster) {
                for (int i = 0; i < COMMANDS_PER_REPLICA * cluster.size(); i++) {
                    @SuppressWarnings("unchecked")
                    final ReplicationLog<Revision> log =
                            (ReplicationLog<Revision>) r.commandExecutor().loadLog(i);

                    assertThat(log.result().major()).isEqualTo(i + 1);
                }
            }
        }
    }

    /**
     * Makes sure that we can stop a replica that's waiting for the initial quorum.
     */
    @Test
    void stopWhileWaitingForInitialQuorum() throws Exception {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(2)
                                      .autoStart(false)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final CompletableFuture<Void> startFuture = cluster.get(0).commandExecutor().start();
            cluster.get(0).commandExecutor().stop().join();

            assertThat(startFuture).hasFailedWithThrowableThat()
                                   .isInstanceOf(InterruptedException.class)
                                   .hasMessageContaining("before joining");
        }
    }

    @Test
    void hierarchicalQuorums() throws Throwable {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(9)
                                      .numGroup(3)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            for (int i = 0; i < cluster.size(); i++) {
                final Map<String, Double> meters = MoreMeters.measureAll(cluster.get(i).meterRegistry());
                assertThat(meters).containsEntry("replica.groupId#value", (i / 3) + 1.0);
            }
            final Replica replica1 = cluster.get(0);

            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult2 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult2.command()).isEqualTo(command1);
            assertThat(commandResult2.result()).isNull();

            withReplica(cluster, replica -> {
                await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command1)));
            });

            withReplica(cluster, replica -> await().until(replica::existsLocalRevision));
            withReplica(cluster, replica -> assertThat(replica.localRevision()).isEqualTo(0L));
        }
    }

    @Timeout(120)
    @ValueSource(booleans = { true, false })
    @ParameterizedTest
    void hierarchicalQuorumsWithFailOver(boolean normalizingPushCommand) throws Throwable {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(9)
                                      .numGroup(3)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            final Replica replica1 = cluster.get(0);
            // Stop Group 3, but we can have a majority of votes from Group 1 and Group 2.
            for (int i = 0; i < cluster.size(); i++) {
                final Replica replica = cluster.get(i);
                if (i / 3 == 2) {
                    replica.commandExecutor().stop().join();
                }
            }

            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult1 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult1.command()).isEqualTo(command1);
            assertThat(commandResult1.result()).isNull();

            for (int i = 0; i < cluster.size(); i++) {
                final Replica replica = cluster.get(i);
                if (i / 3 != 2) {
                    await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command1)));
                }
            }

            // Stop one instance each in Group 1 and Group 2. Normal quorums need 5 instances for a majority of
            // votes if the number of participant is 9.
            // However, hierarchical quorums only need a 4 instances for a majority of votes.
            cluster.get(1).commandExecutor().stop().join();
            cluster.get(4).commandExecutor().stop().join();

            final PushAsIsCommand asIsCommand = executeCommand(replica1, normalizingPushCommand);
            final ReplicationLog<?> commandResult2 = replica1.commandExecutor().loadLog(1);
            assertThat(commandResult2.command()).isEqualTo(asIsCommand);
            assertThat(commandResult2.result()).isInstanceOf(Revision.class);

            // pushAsIs is applied for other replicas.
            await().untilAsserted(() -> verify(cluster.get(2).delegate()).apply(eq(asIsCommand)));
            await().untilAsserted(() -> verify(cluster.get(3).delegate()).apply(eq(asIsCommand)));
            await().untilAsserted(() -> verify(cluster.get(5).delegate()).apply(eq(asIsCommand)));

            // Stop one instance in Group 1. The hierarchical quorums is not working anymore.
            cluster.get(2).commandExecutor().stop().join();

            final Command<Void> command3 = Command.createRepository(Author.SYSTEM, "project", "repo3");
            assertThatThrownBy(() -> replica1.commandExecutor().execute(command3).get(10, TimeUnit.SECONDS))
                    .isInstanceOf(TimeoutException.class);

            // Restart two instances in Group 3, so the hierarchical quorums should be working again.
            final CompletableFuture<Void> replica7Start = cluster.get(7).commandExecutor().start();
            final CompletableFuture<Void> replica8Start = cluster.get(8).commandExecutor().start();
            replica7Start.join();
            replica8Start.join();

            // The command executed while the Group 3 was down should be relayed.
            await().untilAsserted(() -> verify(cluster.get(7).delegate()).apply(eq(asIsCommand)));
            await().untilAsserted(() -> verify(cluster.get(8).delegate()).apply(eq(asIsCommand)));

            await().untilAsserted(() -> verify(cluster.get(0).delegate()).apply(eq(command3)));
            await().untilAsserted(() -> verify(cluster.get(3).delegate()).apply(eq(command3)));
            await().untilAsserted(() -> verify(cluster.get(5).delegate()).apply(eq(command3)));
            await().untilAsserted(() -> verify(cluster.get(7).delegate()).apply(eq(command3)));
            await().untilAsserted(() -> verify(cluster.get(8).delegate()).apply(eq(command3)));
        }
    }

    private static PushAsIsCommand executeCommand(Replica replica1, boolean normalizingPush) {
        if (normalizingPush) {
            final Command<Revision> pushCommand =
                    Command.push(0L, Author.SYSTEM, "project", "repo1", new Revision(1),
                                 "summary", "detail",
                                 Markup.PLAINTEXT,
                                 ImmutableList.of(pushChange));

            final PushAsIsCommand asIsCommand = (PushAsIsCommand) pushCommand;

            assertThat(replica1.commandExecutor().execute(pushCommand).join())
                    .isEqualTo(new Revision(2));
            return asIsCommand;
        } else {
            final BiFunction<Revision, JsonNode, JsonNode> transformer = (revision, jsonNode) -> {
                final JsonNode oldContent = pushChange.content();
                assertThat(jsonNode).isEqualTo(oldContent);
                final JsonNode newContent = oldContent.deepCopy();
                ((ObjectNode) newContent).put("a", "c");
                return newContent;
            };
            final ContentTransformer<JsonNode> contentTransformer = new ContentTransformer<>(
                    pushChange.path(), EntryType.JSON, transformer);
            final Command<CommitResult> transformCommand =
                    Command.transform(0L, Author.SYSTEM, "project", "repo1", new Revision(1),
                                      "summary", "detail",
                                      Markup.PLAINTEXT, contentTransformer);

            assert transformCommand instanceof TransformCommand;
            final PushAsIsCommand asIsCommand =
                    ((TransformCommand) transformCommand).asIs(
                            CommitResult.of(new Revision(2), ImmutableList.of(normalizedChange)));

            assertThat(replica1.commandExecutor().execute(transformCommand).join().revision())
                    .isEqualTo(new Revision(2));
            return asIsCommand;
        }
    }

    @Test
    void hierarchicalQuorums_writingOnZeroWeightReplica() throws Throwable {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(9)
                                      .numGroup(3)
                                      .weightMappingFunction((groupId, serverId) -> serverId == 1 ? 0 : 1)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            // The replica1, which has zero-weight, should be excluded from the hierarchical quorums.
            // However the communication with ZooKeeper cluster should work correctly.
            final Replica replica1 = cluster.get(0);

            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult1 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult1.command()).isEqualTo(command1);
            assertThat(commandResult1.result()).isNull();

            for (Replica replica : cluster) {
                await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command1)));
            }
        }
    }

    @Test
    void hierarchicalQuorums_replayingOnZeroWeightReplica() throws Throwable {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(9)
                                      .numGroup(3)
                                      .weightMappingFunction((groupId, serverId) -> serverId == 2 ? 0 : 1)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            final Replica replica1 = cluster.get(0);
            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult1 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult1.command()).isEqualTo(command1);
            assertThat(commandResult1.result()).isNull();

            // The ReplicationLog should be relayed to replica2 which has zero-weight.
            for (Replica replica : cluster) {
                await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command1)));
            }
        }
    }

    private static void withReplica(Cluster cluster, ThrowingConsumer<Replica> consumer)
            throws Throwable {
        for (Replica replica : cluster) {
            consumer.accept(replica);
        }
    }

    @Test
    void lockTimeout() throws Exception {
        final AtomicBoolean isSlow = new AtomicBoolean();
        final AtomicBoolean ranSlow = new AtomicBoolean();
        final Supplier<Function<Command<?>, CompletableFuture<?>>> mockDelegate = () -> command -> {
            if (isSlow.get()) {
                ranSlow.set(true);
                return CompletableFuture.supplyAsync(() -> {
                    try {
                        Thread.sleep(15000);
                    } catch (InterruptedException ignored) {
                        // Ignore
                    }
                    return null;
                }, CommonPools.blockingTaskExecutor());
            } else {
                return newMockDelegate().apply(command);
            }
        };

        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(1)
                                      .build(mockDelegate)) {

            final Replica replica = cluster.get(0);
            final ZooKeeperCommandExecutor executor = replica.commandExecutor();

            isSlow.set(true);
            final Command<Void> command = Command.createRepository(Author.SYSTEM, "project", "repo1");
            executor.execute(command);
            // Wait until the first command is executed.
            await().untilAsserted(() -> assertThat(ranSlow).isTrue());

            final CompletableFuture<Void> result = executor.execute(command);
            await().between(Duration.ofSeconds(9), Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(result.isCompletedExceptionally()).isTrue();
                final Throwable cause = catchThrowable(result::join);
                assertThat(cause).isInstanceOf(CompletionException.class);
                assertThat(cause.getCause()).isInstanceOf(LockAcquireTimeoutException.class)
                                            .hasMessageContaining(
                                                    "failed to acquire a lock for /project in time");
            });
        }
    }

    @Test
    void metrics() throws Exception {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(1)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            final Map<String, Double> meters = MoreMeters.measureAll(cluster.get(0).meterRegistry());
            meters.forEach((k, v) -> logger.debug("{}={}", k, v));
            assertThat(meters).containsKeys("executor#total{name=zkCommandExecutor}",
                                            "executor#total{name=zkLeaderSelector}",
                                            "executor#total{name=zkLogWatcher}",
                                            "replica.has.leadership#value",
                                            "replica.id#value",
                                            "replica.last.replayed.revision#value",
                                            "replica.leader.id#value",
                                            "replica.read.only#value",
                                            "replica.replicating#value",
                                            "replica.zk.alive.client.connections#value",
                                            "replica.zk.approximate.data.size#value",
                                            "replica.zk.data.dir.size#value",
                                            "replica.zk.ephemerals#value",
                                            "replica.zk.state#value",
                                            "replica.zk.last.processed.zxid#value",
                                            "replica.zk.latency#value{type=avg}",
                                            "replica.zk.latency#value{type=max}",
                                            "replica.zk.latency#value{type=min}",
                                            "replica.zk.log.dir.size#value",
                                            "replica.zk.logs.children#value",
                                            "replica.zk.logs.delete.result#count{result=below_limit}",
                                            "replica.zk.logs.delete.result#count{result=no_deletion}",
                                            "replica.zk.logs.delete.result#count{result=deleted}",
                                            "replica.zk.logs.delete.result#count{result=failure}",
                                            "replica.zk.nodes#value",
                                            "replica.zk.outstanding.requests#value",
                                            "replica.zk.packets.received#count",
                                            "replica.zk.packets.sent#count",
                                            "replica.zk.watches#value");
        }
    }

    @Test
    void leaderIdMetric() throws Exception {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(3)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica leader = awaitLeaderIdMetric(cluster);

            leader.commandExecutor().stop().join();
            assertThat(MoreMeters.measureAll(leader.meterRegistry()))
                    .containsEntry("replica.leader.id#value", -1.0);

            final List<Replica> others = cluster.stream()
                                                .filter(r -> r != leader)
                                                .collect(ImmutableList.toImmutableList());
            final Replica newLeader = awaitLeaderIdMetric(others);
            assertThat(newLeader).isNotSameAs(leader);
        }
    }

    @Test
    void leaderIdMetricIsUnknownWhenQuorumIsLost() throws Exception {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(3)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica leader = awaitLeaderIdMetric(cluster);

            // Stop the other replicas so that the leader loses the quorum.
            // LeaderSelector.getLeader() keeps retrying while disconnected, so the metric must be reset
            // by the connection state change rather than by a failed lookup.
            for (Replica replica : cluster) {
                if (replica != leader) {
                    replica.commandExecutor().stop().join();
                }
            }

            await().untilAsserted(() -> assertThat(MoreMeters.measureAll(leader.meterRegistry()))
                    .containsEntry("replica.leader.id#value", -1.0));
        }
    }

    /**
     * Waits until all the specified replicas report the same {@code replica.leader.id} which points to
     * the replica whose {@code replica.has.leadership} is {@code 1}, and returns the leader.
     */
    private static Replica awaitLeaderIdMetric(List<Replica> replicas) {
        final AtomicReference<Replica> leaderRef = new AtomicReference<>();
        await().untilAsserted(() -> {
            final List<Replica> leaders =
                    replicas.stream()
                            .filter(r -> Double.valueOf(1.0).equals(
                                    MoreMeters.measureAll(r.meterRegistry())
                                              .get("replica.has.leadership#value")))
                            .collect(ImmutableList.toImmutableList());
            assertThat(leaders).hasSize(1);
            final Replica leader = leaders.get(0);
            for (Replica replica : replicas) {
                assertThat(MoreMeters.measureAll(replica.meterRegistry()))
                        .containsEntry("replica.leader.id#value",
                                       (double) leader.commandExecutor().replicaId());
            }
            leaderRef.set(leader);
        });
        return leaderRef.get();
    }

    @Test
    void participantId() {
        assertThat(ZooKeeperCommandExecutor.participantId(new Participant("3", true))).isEqualTo(3);
        // Not a leader
        assertThat(ZooKeeperCommandExecutor.participantId(new Participant("3", false))).isEqualTo(-1);
        // No leader node
        assertThat(ZooKeeperCommandExecutor.participantId(new Participant("", false))).isEqualTo(-1);
        // The default ID of LeaderSelector, which is the host address
        assertThat(ZooKeeperCommandExecutor.participantId(new Participant("127.0.0.1", true)))
                .isEqualTo(-1);
    }

    @Test
    void testForcePush() throws Exception {
        try (Cluster cluster = Cluster.builder()
                                      .numReplicas(9)
                                      .numGroup(3)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {

            final Replica replica1 = cluster.get(0);

            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "project", "repo1");
            replica1.commandExecutor().execute(command1).join();

            final ReplicationLog<?> commandResult1 = replica1.commandExecutor().loadLog(0);
            assertThat(commandResult1.command()).isEqualTo(command1);
            assertThat(commandResult1.result()).isNull();
            awaitUntilReplicated(cluster, command1);

            final Command<Void> readOnlyCommand =
                    Command.updateServerStatus(ServerStatus.REPLICATION_ONLY);
            replica1.commandExecutor().execute(readOnlyCommand).join();
            assertThat(replica1.commandExecutor().isWritable()).isFalse();
            final ReplicationLog<?> commandResult2 = replica1.commandExecutor().loadLog(1);
            assertThat(commandResult2.command()).isEqualTo(readOnlyCommand);
            awaitUntilReplicated(cluster, readOnlyCommand);

            final Command<Revision> pushCommand =
                    Command.push(0L, Author.SYSTEM, "project", "repo1", new Revision(1),
                                 "summary", "detail",
                                 Markup.PLAINTEXT,
                                 ImmutableList.of(pushChange));

            final PushAsIsCommand asIsCommand = (PushAsIsCommand) pushCommand;

            assertThatThrownBy(() -> replica1.commandExecutor().execute(pushCommand))
                    .isInstanceOf(ReadOnlyException.class)
                    .hasMessageContaining("running in read-only mode.");

            final Command<Revision> forceNormalizingPush = Command.forcePush(pushCommand);
            assertThat(replica1.commandExecutor().execute(forceNormalizingPush).join())
                    .isEqualTo(new Revision(2));
            final ReplicationLog<?> commandResult3 = replica1.commandExecutor().loadLog(2);
            // The content of force push is changed to PushAsIsCommand.
            final Command<Revision> forceAsIsCommand = Command.forcePush(asIsCommand);
            assertThat(commandResult3.command()).isEqualTo(forceAsIsCommand);
            assertThat(commandResult3.result()).isInstanceOf(Revision.class);

            // pushAsIs is applied for other replicas.
            for (int i = 1; i < cluster.size(); i++) {
                final Replica replica = cluster.get(i);
                await().untilAsserted(() -> verify(replica.delegate()).apply(eq(forceAsIsCommand)));
            }
        }
    }

    @Test
    void testLogMetaSerde() throws JsonProcessingException {
        final LogMeta logMeta = new LogMeta(1, 1L, 10, false, false);
        logMeta.appendBlock(1);
        logMeta.appendBlock(2);
        logMeta.appendBlock(3);
        assertThat(logMeta.blocks()).containsExactly(1L, 2L, 3L);
        final String jsonStr = Jackson.writeValueAsString(logMeta);
        final LogMeta deserialized = Jackson.readValue(jsonStr, LogMeta.class);
        assertThat(deserialized).isEqualTo(logMeta);
    }

    @Test
    void testLogMetaSerde_excludeNull() throws JsonProcessingException {
        final LogMeta logMeta = new LogMeta(1, 1L, 10, null, null);
        logMeta.appendBlock(1);
        logMeta.appendBlock(2);
        logMeta.appendBlock(3);
        assertThat(logMeta.blocks()).containsExactly(1L, 2L, 3L);
        final String jsonStr = Jackson.writeValueAsString(logMeta);
        assertThatJson(jsonStr).isEqualTo("{\"replicaId\":1,\"timestamp\":1,\"size\":10,\"blocks\":[1,2,3]}");
        final LogMeta deserialized = Jackson.readValue(jsonStr, LogMeta.class);
        assertThat(deserialized).isEqualTo(logMeta);
    }

    /**
     * A self-originated command is applied locally before its log is stored, so storeLog advances
     * lastReplayedRevision past it. The replay loop must therefore never revisit (and re-execute) it.
     */
    @Test
    @Timeout(60)
    void replayDoesNotReExecuteSelfOriginatedCommands() throws Exception {
        try (Cluster cluster = Cluster.of(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica replica = cluster.get(0);
            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "p", "repo1");
            final Command<Void> command2 = Command.createRepository(Author.SYSTEM, "p", "repo2");
            final Command<Void> command3 = Command.createRepository(Author.SYSTEM, "p", "repo3");
            replica.commandExecutor().execute(command1).join();
            replica.commandExecutor().execute(command2).join();
            replica.commandExecutor().execute(command3).join();

            // Progress advances contiguously and each command is applied exactly once.
            await().untilAsserted(() -> assertThat(replica.localRevision()).isEqualTo(2L));
            verify(replica.delegate(), times(1)).apply(eq(command1));
            verify(replica.delegate(), times(1)).apply(eq(command2));
            verify(replica.delegate(), times(1)).apply(eq(command3));
            assertThat(replica.commandExecutor().isWritable()).isTrue();
        }
    }

    /**
     * Restoring a replica by rewinding last_revision (e.g. rebuilding local data from the ZooKeeper
     * log) must replay every revision, including the ones this replica originated, because the local
     * data no longer reflects them.
     */
    @Test
    @Timeout(60)
    void replaysEveryRevisionAfterLastRevisionReset() throws Exception {
        try (Cluster cluster = Cluster.of(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica replica = cluster.get(0);
            final Command<Void> command1 = Command.createRepository(Author.SYSTEM, "p", "repo1");
            final Command<Void> command2 = Command.createRepository(Author.SYSTEM, "p", "repo2");
            replica.commandExecutor().execute(command1).join();
            replica.commandExecutor().execute(command2).join();
            await().untilAsserted(() -> verify(replica.delegate(), times(1)).apply(eq(command1)));
            await().untilAsserted(() -> verify(replica.delegate(), times(1)).apply(eq(command2)));

            // Keep the ZooKeeper log but rewind the local progress file, then restart.
            replica.commandExecutor().stop().join();
            java.nio.file.Files.writeString(
                    new File(replica.dataDir(), "last_revision").toPath(), "-1");
            replica.commandExecutor().start().join();

            // Both revisions are replayed again instead of being skipped.
            await().untilAsserted(() -> verify(replica.delegate(), times(2)).apply(eq(command1)));
            await().untilAsserted(() -> verify(replica.delegate(), times(2)).apply(eq(command2)));
            assertThat(replica.commandExecutor().isWritable()).isTrue();
        }
    }

    @Test
    @Timeout(60)
    void rejectsStartupAfterZooKeeperHistoryResetWithRetainedCheckpoint() throws Exception {
        try (Cluster cluster = Cluster.builder().numReplicas(1)
                                      .build(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica replica = cluster.get(0);
            replica.commandExecutor().execute(Command.createProject(Author.SYSTEM, "p")).join();
            replica.commandExecutor().execute(Command.createRepository(Author.SYSTEM, "p", "r")).join();
            assertThat(replica.localRevision()).isEqualTo(1L);

            replica.commandExecutor().stop().join();
            final Path zkDir = new File(replica.dataDir(), "_zookeeper").toPath();
            try (Stream<Path> paths = Files.walk(zkDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }

            assertThatThrownBy(() -> replica.commandExecutor().start().join())
                    .hasRootCauseInstanceOf(ReplicationException.class)
                    .hasMessageContaining("ZooKeeper command history is empty");
            assertThat(replica.commandExecutor().isStarted()).isFalse();
            assertThat(replica.localRevision()).isEqualTo(1L);
        }
    }

    /**
     * Commands originated concurrently by different replicas must all converge on every replica:
     * none may be skipped because a higher-numbered local revision raced ahead of a lower one.
     */
    @Test
    @Timeout(120)
    void crossReplicaCommandsConverge() throws Exception {
        try (Cluster cluster = Cluster.of(ZooKeeperCommandExecutorTest::newMockDelegate)) {
            final Replica replica1 = cluster.get(0);
            final Replica replica2 = cluster.get(1);

            final int pairs = 10;
            final Command<?>[] commands = new Command<?>[pairs * 2];
            final CompletableFuture<?>[] futures = new CompletableFuture<?>[pairs * 2];
            for (int i = 0; i < pairs; i++) {
                final Command<Void> a = Command.createRepository(Author.SYSTEM, "alpha", "r" + i);
                final Command<Void> b = Command.createRepository(Author.SYSTEM, "beta", "r" + i);
                commands[i * 2] = a;
                commands[i * 2 + 1] = b;
                // Originate from both replicas without awaiting so their stores interleave.
                futures[i * 2] = replica1.commandExecutor().execute(a);
                futures[i * 2 + 1] = replica2.commandExecutor().execute(b);
            }
            CompletableFuture.allOf(futures).join();

            // Every command must be applied exactly once on every replica; none skipped, none doubled.
            for (Command<?> command : commands) {
                for (Replica replica : cluster) {
                    await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command)));
                }
            }
            await().untilAsserted(() -> assertThat(replica1.localRevision()).isEqualTo(19L));
            await().untilAsserted(() -> assertThat(replica2.localRevision()).isEqualTo(19L));
        }
    }

    /**
     * A command still in flight when the executor stops must finish its storeLog and record its
     * progress durably, so the command is not replayed and re-executed on the next start-up.
     */
    @Test
    @Timeout(60)
    void inFlightCommandOnStopIsRecordedAndNotReplayed() throws Exception {
        final CountDownLatch executeEntered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final Supplier<Function<Command<?>, CompletableFuture<?>>> delegateSupplier = () -> {
            final Function<Command<?>, CompletableFuture<?>> base = newMockDelegate();
            return command -> {
                if (command != null && command.type() == CommandType.CREATE_REPOSITORY) {
                    // Park after execute() but before storeLog() so we can stop while it is in flight.
                    executeEntered.countDown();
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            proceed.await();
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }
                        return null;
                    }, CommonPools.blockingTaskExecutor());
                }
                return base.apply(command);
            };
        };

        try (Cluster cluster = Cluster.builder().numReplicas(1).build(delegateSupplier)) {
            final Replica self = cluster.get(0);
            self.commandExecutor().execute(Command.createProject(Author.SYSTEM, "p")).join();
            await().untilAsserted(() -> assertThat(self.localRevision()).isEqualTo(0L));

            // Originate a command, park it before storeLog, then stop while it is in flight.
            final CompletableFuture<Void> blocked =
                    self.commandExecutor().execute(Command.createRepository(Author.SYSTEM, "p", "r"));
            assertThat(executeEntered.await(10, TimeUnit.SECONDS)).isTrue();
            final CompletableFuture<Void> stopFuture = self.commandExecutor().stop();
            proceed.countDown();
            blocked.join();
            stopFuture.join();

            // Its progress was recorded during shutdown, so the restart does not replay it again.
            assertThat(self.localRevision()).isEqualTo(1L);
            self.commandExecutor().start().join();
            assertThat(self.commandExecutor().isWritable()).isTrue();
            assertThat(self.localRevision()).isEqualTo(1L);
        }
    }

    /**
     * A replay still in flight when the executor stops must finish and record its progress durably,
     * because closing the log watcher cancels its tasks with an interrupt. Otherwise the command is
     * applied to the local data while last_revision is not advanced, and the next start-up applies it
     * a second time.
     */
    @Test
    @Timeout(120)
    void inFlightReplayOnStopIsRecordedAndNotReplayed() throws Exception {
        final CountDownLatch replayEntered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final AtomicInteger replayCount = new AtomicInteger();
        final AtomicInteger replicaIndex = new AtomicInteger();
        final Supplier<Function<Command<?>, CompletableFuture<?>>> delegateSupplier = () -> {
            final boolean replaying = replicaIndex.getAndIncrement() == 1;
            final Function<Command<?>, CompletableFuture<?>> base = newMockDelegate();
            return command -> {
                if (replaying && command != null && command.type() == CommandType.CREATE_REPOSITORY) {
                    // Park inside replayLogs() so we can stop while the replay is in flight.
                    replayCount.incrementAndGet();
                    replayEntered.countDown();
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            proceed.await();
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }
                        return null;
                    }, CommonPools.blockingTaskExecutor());
                }
                return base.apply(command);
            };
        };

        try (Cluster cluster = Cluster.builder().numReplicas(3).build(delegateSupplier)) {
            final Replica origin = cluster.get(0);
            final Replica replaying = cluster.get(1);
            origin.commandExecutor().execute(Command.createProject(Author.SYSTEM, "p")).join();
            await().untilAsserted(() -> assertThat(replaying.localRevision()).isEqualTo(0L));

            // Park the replay of revision 1, then stop while it is in flight.
            origin.commandExecutor().execute(Command.createRepository(Author.SYSTEM, "p", "r")).join();
            assertThat(replayEntered.await(10, TimeUnit.SECONDS)).isTrue();
            final CompletableFuture<Void> stopFuture = replaying.commandExecutor().stop();
            // The shutdown must not finish while the replay is parked; that is the barrier doing its job.
            assertThatThrownBy(() -> stopFuture.get(3, TimeUnit.SECONDS))
                    .isInstanceOf(TimeoutException.class);
            proceed.countDown();
            stopFuture.join();

            // The replay finished before the log watcher was closed, so its progress is durable.
            assertThat(replaying.localRevision()).isEqualTo(1L);

            // Catch up on a later revision to prove revision 1 was not applied a second time.
            replaying.commandExecutor().start().join();
            origin.commandExecutor().execute(Command.createProject(Author.SYSTEM, "p2")).join();
            await().untilAsserted(() -> assertThat(replaying.localRevision()).isEqualTo(2L));
            assertThat(replayCount).hasValue(1);
            assertThat(replaying.commandExecutor().isWritable()).isTrue();
        }
    }

    private static <T> void awaitUntilReplicated(Cluster cluster, Command<T> command) {
        for (int i = 0; i < cluster.size(); i++) {
            final Replica replica = cluster.get(i);
            await().untilAsserted(() -> verify(replica.delegate()).apply(eq(command)));
        }
    }

    @SuppressWarnings("unchecked")
    static <T> Function<Command<?>, CompletableFuture<?>> newMockDelegate() {
        final Function<Command<T>, CompletableFuture<T>> delegate = mock(Function.class);
        final AtomicInteger revisionCounter = new AtomicInteger(1);
        lenient().when(delegate.apply(argThat(x -> x == null || x.type().resultType() == Void.class)))
                 .thenReturn(completedFuture(null));

        lenient().when(delegate.apply(argThat(x -> x != null && maybeUnwrapForcePush(x).type().resultType() ==
                                                                Revision.class)))
                 .then(invocation -> completedFuture(new Revision(revisionCounter.incrementAndGet())));

        lenient().when(delegate.apply(argThat(x -> x != null && maybeUnwrapForcePush(x).type().resultType() ==
                                                                CommitResult.class)))
                 .then(invocation -> {
                     final Revision revision = new Revision(revisionCounter.incrementAndGet());
                     Object argument = invocation.getArgument(0);
                     if (argument instanceof ForcePushCommand) {
                         argument = ((ForcePushCommand<?>) argument).delegate();
                     }
                     if (argument instanceof NormalizingPushCommand) {
                         final NormalizingPushCommand normalizingPushCommand =
                                 (NormalizingPushCommand) argument;
                         assertThat(normalizingPushCommand.type()).isSameAs(CommandType.NORMALIZING_PUSH);
                         if (normalizingPushCommand.changes().equals(
                                 ImmutableList.of(pushChange))) {
                             return completedFuture(
                                     CommitResult.of(revision, ImmutableList.of(normalizedChange)));
                         }
                     }

                     if (argument instanceof TransformCommand) {
                         final TransformCommand pushCommand =
                                 (TransformCommand) argument;
                         assertThat(pushCommand.type()).isSameAs(CommandType.TRANSFORM);
                         final BiFunction<Revision, JsonNode, JsonNode> transformer =
                                 (BiFunction<Revision, JsonNode, JsonNode>) pushCommand.transformer()
                                                                                       .transformer();
                         final JsonNode applied = transformer.apply(null, pushChange.content());
                         assertThat(applied).isEqualTo(JsonNodeFactory.instance.objectNode().put("a", "c"));
                         return completedFuture(
                                 CommitResult.of(revision, ImmutableList.of(normalizedChange)));
                     }
                     return completedFuture(CommitResult.of(revision, ImmutableList.of()));
                 });

        return (Function<Command<?>, CompletableFuture<?>>) (Function<?, ?>) delegate;
    }

    private static <T> Command<T> maybeUnwrapForcePush(Command<T> command) {
        if (command instanceof ForcePushCommand) {
            return ((ForcePushCommand<T>) command).delegate();
        }
        return command;
    }
}
