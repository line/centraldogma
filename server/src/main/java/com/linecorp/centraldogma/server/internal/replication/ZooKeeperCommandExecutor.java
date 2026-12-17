/*
 * Copyright 2017 LINE Corporation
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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.Objects.requireNonNull;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.apache.curator.RetryPolicy;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.imps.CuratorFrameworkState;
import org.apache.curator.framework.recipes.cache.PathChildrenCache;
import org.apache.curator.framework.recipes.cache.PathChildrenCacheEvent;
import org.apache.curator.framework.recipes.cache.PathChildrenCacheListener;
import org.apache.curator.framework.recipes.leader.LeaderSelector;
import org.apache.curator.framework.recipes.leader.LeaderSelectorListener;
import org.apache.curator.framework.recipes.leader.Participant;
import org.apache.curator.framework.recipes.locks.InterProcessMutex;
import org.apache.curator.framework.state.ConnectionState;
import org.apache.curator.retry.RetryForever;
import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;
import org.apache.zookeeper.client.ZKClientConfig;
import org.apache.zookeeper.common.ZKConfig;
import org.apache.zookeeper.data.Stat;
import org.apache.zookeeper.server.auth.DigestLoginModule;
import org.apache.zookeeper.server.auth.SASLAuthenticationProvider;
import org.apache.zookeeper.server.quorum.QuorumPeer.ServerState;
import org.apache.zookeeper.server.quorum.QuorumPeerConfig;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.luben.zstd.Zstd;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.escape.Escaper;
import com.google.common.escape.Escapers;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;

import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.centraldogma.common.LockAcquireTimeoutException;
import com.linecorp.centraldogma.common.Revision;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.server.ZooKeeperReplicationConfig;
import com.linecorp.centraldogma.server.ZooKeeperServerConfig;
import com.linecorp.centraldogma.server.command.AbstractCommandExecutor;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.command.CommandType;
import com.linecorp.centraldogma.server.command.CommitResult;
import com.linecorp.centraldogma.server.command.ExecutionContext;
import com.linecorp.centraldogma.server.command.ForcePushCommand;
import com.linecorp.centraldogma.server.command.NormalizableCommit;
import com.linecorp.centraldogma.server.command.RepositoryCommand;
import com.linecorp.centraldogma.server.command.UpdateServerStatusCommand;
import com.linecorp.centraldogma.server.internal.command.DefaultExecutionContext;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.netty.util.concurrent.DefaultThreadFactory;

public final class ZooKeeperCommandExecutor
        extends AbstractCommandExecutor implements PathChildrenCacheListener {

    private static final Logger logger = LoggerFactory.getLogger(ZooKeeperCommandExecutor.class);
    private static final Escaper jaasValueEscaper =
            Escapers.builder().addEscape('\"', "\\\"").addEscape('\\', "\\\\").build();
    private static final Joiner colonJoiner = Joiner.on(':');

    private static final String PATH_PREFIX = "/dogma";
    private static final int MAX_BYTES = 1024 * 1023; // Max size in document is 1M. but safety.

    // Log revision should be started at 0 and be increased by 1. Do not create any changes without creating
    // a log node, because otherwise the consistency of the log revision will be broken. Also, we should use
    // zk 3.4.x or later version, because deleting a log node in an older version will break consistency as
    // well.

    private static final String LOG_PATH = "logs";

    private static final String LOG_BLOCK_PATH = "log_blocks";

    private static final String LOCK_PATH = "lock";

    private static final String LEADER_PATH = "leader";

    private static final RetryPolicy RETRY_POLICY_ALWAYS = new RetryForever(500);
    private static final RetryPolicy RETRY_POLICY_NEVER = (retryCount, elapsedTimeMs, sleeper) -> false;

    private static final ExecutionContext REPLAY_CONTEXT = new DefaultExecutionContext(true);

    private final ConcurrentMap<String, InterProcessMutex> mutexMap = new ConcurrentHashMap<>();
    private final Map<String, ReplicationMetrics> replicationTimings = new ConcurrentHashMap<>();

    private final ZooKeeperReplicationConfig cfg;
    private final Clock clock;
    private final File revisionFile;
    private final File zkConfFile;
    private final File zkDataDir;
    private final File zkLogDir;
    private final CommandExecutor delegate;
    private final MeterRegistry meterRegistry;
    private final Counter deleteLogsBelowLimitCounter;
    private final Counter deleteLogsNoDeletionCounter;
    private final Counter deleteLogsDeletedCounter;
    private final Counter deleteLogsFailureCounter;

    @Nullable
    private final String zone;

    // Failing to acquire a lock is a critical problem, so we wait as much as we can.
    private long lockTimeoutNanos = TimeUnit.MINUTES.toNanos(1);
    private long leaderIdUpdateIntervalMillis = TimeUnit.SECONDS.toMillis(10);

    private volatile EmbeddedZooKeeper quorumPeer;
    private volatile CuratorFramework curator;
    private volatile RetryPolicy retryPolicy = RETRY_POLICY_NEVER;
    private volatile ExecutorService executor;
    private volatile ExecutorService logWatcherExecutor;
    private volatile PathChildrenCache logWatcher;
    private volatile OldLogRemover oldLogRemover;
    private volatile ExecutorService leaderSelectorExecutor;
    private volatile LeaderSelector leaderSelector;
    @Nullable
    private volatile ZoneLeaderPluginsRunner zonePluginsRunner;
    @Nullable
    private volatile ExecutorService zoneLeaderSelectorExecutor;
    @Nullable
    private volatile LeaderSelector zoneLeaderSelector;
    // LeaderSelector.getLeader() sends a request to ZooKeeper and may block while the connection is lost,
    // so the observed leader IDs are updated by this executor and the gauges only read the last values.
    @Nullable
    private volatile ScheduledExecutorService leaderIdUpdater;
    // The ID of the replica which is observed as the leader. -1 if unknown.
    private volatile int leaderId = -1;
    // The ID of the replica which is observed as the zone leader. -1 if unknown.
    private volatile int zoneLeaderId = -1;
    // Whether the connection to ZooKeeper is available. While it is not, the leader is unknown.
    // Note that LeaderSelector.getLeader() does not fail but keeps retrying while the connection is lost
    // because the retry policy is RETRY_POLICY_ALWAYS, so the connection state is tracked separately.
    private volatile boolean leaderIdObservable;
    private final AtomicBoolean leaderIdUpdatePending = new AtomicBoolean();
    // Guards leaderIdGeneration and the updates of leaderId and zoneLeaderId by a lookup.
    private final Object leaderIdLock = new Object();
    // Incremented whenever the connection to ZooKeeper is lost, so that a lookup which started before
    // the disconnection does not publish the leader ID it got from the previous connection.
    private long leaderIdGeneration;
    private volatile boolean createdParentNodes;
    private volatile boolean starting;
    private volatile boolean canReplicate;
    // Highest ZooKeeper revision whose effect is in local data
    private volatile long lastReplayedRevision = -1;

    private class OldLogRemover implements LeaderSelectorListener {
        volatile boolean hasLeadership;

        @Override
        public void stateChanged(CuratorFramework client, ConnectionState newState) {
            logger.info("The connection state of the leader selector has been changed to {}: {}",
                        newState, replicaId());
            onConnectionStateChanged(newState);
        }

        @Override
        public void takeLeadership(CuratorFramework client) throws Exception {
            final ListenerInfo listenerInfo = ZooKeeperCommandExecutor.this.listenerInfo;
            if (listenerInfo == null) {
                // Stopped.
                return;
            }

            logger.info("Taking leadership: {}", replicaId());
            updateLeaderIdsLater();
            try {
                hasLeadership = true;
                if (listenerInfo.onTakeLeadership != null) {
                    listenerInfo.onTakeLeadership.run();
                }

                final long cleanupIntervalMillis = Math.min(TimeUnit.MINUTES.toMillis(1),
                                                            cfg.minLogAgeMillis());
                while (curator.getState() == CuratorFrameworkState.STARTED) {
                    try {
                        deleteLogs();
                    } catch (InterruptedException e) {
                        // Leadership is being released.
                        throw e;
                    } catch (Exception e) {
                        deleteLogsFailureCounter.increment();
                        throw e;
                    }
                    synchronized (this) {
                        // Recheck aged logs even when rejected writes produce no child event.
                        wait(cleanupIntervalMillis);
                    }
                }
            } catch (InterruptedException e) {
                // Leader selector has been closed.
            } catch (Exception e) {
                logger.error("Leader stopped due to an unexpected exception:", e);
            } finally {
                hasLeadership = false;
                logger.info("Releasing leadership: {}", replicaId());
                updateLeaderIdsLater();
                if (listenerInfo.onReleaseLeadership != null) {
                    listenerInfo.onReleaseLeadership.run();
                }

                if (ZooKeeperCommandExecutor.this.listenerInfo != null) {
                    // Requeue only when the executor is not stopped.
                    leaderSelector.requeue();
                }
            }
        }

        public synchronized void touch() {
            notify();
        }

        private void deleteLogs() throws Exception {
            final List<String> children = curator.getChildren().forPath(absolutePath(LOG_PATH));
            if (children.size() <= cfg.minimumLogCount()) {
                deleteLogsBelowLimitCounter.increment();
                return;
            }

            final long minAllowedTimestamp = clock.millis() - cfg.minLogAgeMillis();
            final int targetCount = children.size() - cfg.minimumLogCount();
            final List<String> deletedPaths = new ArrayList<>(targetCount);
            children.sort(Comparator.comparingLong(Long::parseLong));
            try {
                for (int i = 0; i < targetCount; ++i) {
                    final String childName = children.get(i);
                    final String logPath = absolutePath(LOG_PATH, childName);
                    final LogMeta logMeta = readLogMeta(logPath);
                    if (logMeta == null) {
                        continue;
                    }

                    if (logMeta.timestamp() >= minAllowedTimestamp) {
                        // Do not delete the logs that are not old enough.
                        // We can break the loop here because the 'children' has been sorted by
                        // insertion order (sequence value).
                        break;
                    }

                    // Delete the log blocks first, so that we never have dangling log blocks.
                    for (long blockId : logMeta.blocks()) {
                        final String blockPath = absolutePath(LOG_BLOCK_PATH) + '/' + pathFromRevision(blockId);
                        deleteLogBlock(logPath, logMeta, blockPath, deletedPaths);
                    }
                    deleteLog(logPath, logMeta, deletedPaths);
                }
            } finally {
                logger.info("Deleted ZooKeeper nodes: {}", deletedPaths);
            }
            if (deletedPaths.isEmpty()) {
                deleteLogsNoDeletionCounter.increment();
            } else {
                deleteLogsDeletedCounter.increment();
            }
        }

        @Nullable
        private LogMeta readLogMeta(String logPath) throws Exception {
            try {
                return Jackson.readValue(curator.getData().forPath(logPath), LogMeta.class);
            } catch (KeeperException e) {
                if (e.code() == KeeperException.Code.NONODE) {
                    logger.warn("Attempted to read a missing log from ZooKeeper; " +
                                "maybe deleted already? logPath: {}", logPath, e);
                    return null;
                } else {
                    throw e;
                }
            }
        }

        private void deleteLog(String logPath, LogMeta logMeta, List<String> deletedPaths) throws Exception {
            try {
                curator.delete().forPath(logPath);
                deletedPaths.add(logPath);
            } catch (KeeperException e) {
                if (e.code() == KeeperException.Code.NONODE) {
                    logger.warn("Attempted to delete a missing log from ZooKeeper; " +
                                "maybe deleted already? logPath: {}, logMeta: {}", logPath, logMeta, e);
                } else {
                    throw e;
                }
            }
        }

        private void deleteLogBlock(String logPath, LogMeta logMeta, String blockPath,
                                    List<String> deletedPaths) throws Exception {
            try {
                curator.delete().forPath(blockPath);
                deletedPaths.add(blockPath);
            } catch (KeeperException e) {
                if (e.code() == KeeperException.Code.NONODE) {
                    logger.warn("Attempted to delete a missing log block from ZooKeeper; " +
                                "maybe deleted already? blockPath: {}, logPath: {}, logMeta: {}",
                                blockPath, logPath, logMeta, e);
                } else {
                    throw e;
                }
            }
        }
    }

    private class ZoneLeaderPluginsRunner implements LeaderSelectorListener {
        volatile boolean hasLeadership;

        @Override
        public void stateChanged(CuratorFramework client, ConnectionState newState) {
            logger.info("The connection state of the zone {} leader selector has been changed to {}: {}",
                        zone, newState, replicaId());
            onConnectionStateChanged(newState);
        }

        @Override
        public void takeLeadership(CuratorFramework client) throws Exception {
            final ListenerInfo listenerInfo = ZooKeeperCommandExecutor.this.listenerInfo;
            if (listenerInfo == null) {
                // Stopped.
                return;
            }

            logger.info("Taking the {} zone leadership: {}", zone, replicaId());
            updateLeaderIdsLater();
            try {
                hasLeadership = true;
                if (listenerInfo.onTakeZoneLeadership != null) {
                    listenerInfo.onTakeZoneLeadership.run();
                }

                synchronized (this) {
                    // Wait until the zone leadership is lost.
                    wait();
                }
            } catch (InterruptedException e) {
                // Leader selector has been closed.
            } catch (Exception e) {
                logger.error("Leader stopped due to an unexpected exception:", e);
            } finally {
                hasLeadership = false;
                logger.info("Releasing the zone {} leadership: {}", zone, replicaId());
                updateLeaderIdsLater();
                if (listenerInfo.onReleaseZoneLeadership != null) {
                    listenerInfo.onReleaseZoneLeadership.run();
                }

                if (ZooKeeperCommandExecutor.this.listenerInfo != null) {
                    // Requeue only when the executor is not stopped.
                    zoneLeaderSelector.requeue();
                }
            }
        }
    }

    private static final class ListenerInfo {
        @Nullable
        final Runnable onTakeLeadership;
        @Nullable
        final Runnable onReleaseLeadership;
        @Nullable
        final Runnable onTakeZoneLeadership;
        @Nullable
        final Runnable onReleaseZoneLeadership;

        ListenerInfo(@Nullable Runnable onTakeLeadership, @Nullable Runnable onReleaseLeadership,
                     @Nullable Runnable onTakeZoneLeadership, @Nullable Runnable onReleaseZoneLeadership) {
            this.onReleaseLeadership = onReleaseLeadership;
            this.onTakeLeadership = onTakeLeadership;
            this.onTakeZoneLeadership = onTakeZoneLeadership;
            this.onReleaseZoneLeadership = onReleaseZoneLeadership;
        }
    }

    private volatile ListenerInfo listenerInfo;

    public ZooKeeperCommandExecutor(ZooKeeperReplicationConfig cfg,
                                    File dataDir, CommandExecutor delegate,
                                    MeterRegistry meterRegistry,
                                    @Nullable String zone,
                                    @Nullable Consumer<CommandExecutor> onTakeLeadership,
                                    @Nullable Consumer<CommandExecutor> onReleaseLeadership,
                                    @Nullable Consumer<CommandExecutor> onTakeZoneLeadership,
                                    @Nullable Consumer<CommandExecutor> onReleaseZoneLeadership) {
        this(cfg, dataDir, delegate, meterRegistry, zone, onTakeLeadership, onReleaseLeadership,
             onTakeZoneLeadership, onReleaseZoneLeadership, Clock.systemUTC());
    }

    @VisibleForTesting
    ZooKeeperCommandExecutor(ZooKeeperReplicationConfig cfg,
                             File dataDir, CommandExecutor delegate,
                             MeterRegistry meterRegistry,
                             @Nullable String zone,
                             @Nullable Consumer<CommandExecutor> onTakeLeadership,
                             @Nullable Consumer<CommandExecutor> onReleaseLeadership,
                             @Nullable Consumer<CommandExecutor> onTakeZoneLeadership,
                             @Nullable Consumer<CommandExecutor> onReleaseZoneLeadership,
                             Clock clock) {
        super(onTakeLeadership, onReleaseLeadership, onTakeZoneLeadership, onReleaseZoneLeadership);

        this.cfg = requireNonNull(cfg, "cfg");
        this.clock = requireNonNull(clock, "clock");
        requireNonNull(dataDir, "dataDir");
        revisionFile = new File(dataDir.getAbsolutePath() + File.separatorChar + "last_revision");
        zkConfFile = new File(dataDir.getAbsolutePath() + File.separatorChar +
                              "_zookeeper" + File.separatorChar + "config.properties");
        zkDataDir = new File(dataDir.getAbsolutePath() + File.separatorChar +
                             "_zookeeper" + File.separatorChar + "data");
        zkLogDir = new File(dataDir.getAbsolutePath() + File.separatorChar +
                            "_zookeeper" + File.separatorChar + "log");

        this.delegate = requireNonNull(delegate, "delegate");
        this.meterRegistry = requireNonNull(meterRegistry, "meterRegistry");
        deleteLogsBelowLimitCounter = Counter.builder("replica.zk.logs.delete.result")
                                             .tag("result", "below_limit")
                                             .register(meterRegistry);
        deleteLogsNoDeletionCounter = Counter.builder("replica.zk.logs.delete.result")
                                             .tag("result", "no_deletion")
                                             .register(meterRegistry);
        deleteLogsDeletedCounter = Counter.builder("replica.zk.logs.delete.result")
                                          .tag("result", "deleted")
                                          .register(meterRegistry);
        deleteLogsFailureCounter = Counter.builder("replica.zk.logs.delete.result")
                                          .tag("result", "failure")
                                          .register(meterRegistry);
        this.zone = zone;

        // Register the metrics which are accessible even before started.
        Gauge.builder("replica.id", this, self -> replicaId()).register(meterRegistry);
        if (cfg.serverConfig().groupId() != null) {
            Gauge.builder("replica.groupId", this, self -> self.cfg.serverConfig().groupId())
                 .register(meterRegistry);
        }
        Gauge.builder("replica.read.only", this, self -> self.isWritable() ? 0 : 1).register(meterRegistry);
        Gauge.builder("replica.replicating", this, self -> self.isStarted() ? 1 : 0).register(meterRegistry);
        Gauge.builder("replica.has.leadership", this,
                      self -> {
                          final OldLogRemover remover = self.oldLogRemover;
                          return remover != null && remover.hasLeadership ? 1 : 0;
                      })
             .register(meterRegistry);
        if (onTakeZoneLeadership != null) {
            Gauge.builder("replica.has.zone.leadership", this,
                          self -> {
                              final ZoneLeaderPluginsRunner zoneRunner = self.zonePluginsRunner;
                              return zoneRunner != null && zoneRunner.hasLeadership ? 1 : 0;
                          })
                 .tag("zone", zone)
                 .register(meterRegistry);
        }
        Gauge.builder("replica.leader.id", this, self -> self.leaderIdObservable ? self.leaderId : -1)
             .description("The ID of the replica which is observed as the leader, or -1 if unknown")
             .register(meterRegistry);
        if (onTakeZoneLeadership != null) {
            Gauge.builder("replica.zone.leader.id", this,
                          self -> self.leaderIdObservable ? self.zoneLeaderId : -1)
                 .description("The ID of the replica which is observed as the zone leader, or -1 if unknown")
                 .tag("zone", zone)
                 .register(meterRegistry);
        }
        Gauge.builder("replica.last.replayed.revision", this, self -> self.lastReplayedRevision)
             .register(meterRegistry);
    }

    @Override
    public int replicaId() {
        return cfg.serverId();
    }

    @Override
    protected void doStart(@Nullable Runnable onTakeLeadership,
                           @Nullable Runnable onReleaseLeadership,
                           @Nullable Runnable onTakeZoneLeadership,
                           @Nullable Runnable onReleaseZoneLeadership) throws Exception {
        starting = true;
        try {
            final ZKClientConfig zkClientConfig = new ZKClientConfig();
            configureClientMaxBuffer(zkClientConfig, cfg.maximumLogCount(),
                                     ZKClientConfig.CLIENT_MAX_PACKET_LENGTH_DEFAULT, 10);

            // Get the last replayed revision.
            try {
                lastReplayedRevision = getLastReplayedRevision();
            } catch (Exception e) {
                throw new ReplicationException("failed to read " + revisionFile, e);
            }
            listenerInfo = new ListenerInfo(onTakeLeadership, onReleaseLeadership,
                                            onTakeZoneLeadership, onReleaseZoneLeadership);

            // Start the embedded ZooKeeper.
            quorumPeer = startZooKeeper();
            retryPolicy = RETRY_POLICY_ALWAYS;

            // Start the Curator framework.
            curator = CuratorFrameworkFactory.builder()
                                             .connectString("127.0.0.1:" + quorumPeer.getClientPort())
                                             .sessionTimeoutMs(cfg.timeoutMillis())
                                             .connectionTimeoutMs(cfg.timeoutMillis())
                                             .retryPolicy((retryCount, elapsedTimeMs, sleeper) -> {
                                                 if (starting && isStopping()) {
                                                     return false;
                                                 }
                                                 return retryPolicy.allowRetry(retryCount, elapsedTimeMs,
                                                                               sleeper);
                                             })
                                             .zkClientConfig(zkClientConfig)
                                             .build();

            curator.start();
            validateZooKeeperLogsAndRevision();
            createdParentNodes = false;
            createParentNodes();

            // Start the log replay.
            logWatcherExecutor = ExecutorServiceMetrics.monitor(
                    meterRegistry,
                    Executors.newSingleThreadExecutor(
                            new DefaultThreadFactory("zookeeper-log-watcher", true)),
                    "zkLogWatcher");

            logWatcher = new PathChildrenCache(curator, absolutePath(LOG_PATH),
                                               true, false, logWatcherExecutor);
            logWatcher.getListenable().addListener(this, MoreExecutors.directExecutor());
            logWatcher.start();

            // Start the leader selection.
            oldLogRemover = new OldLogRemover();
            leaderSelectorExecutor = ExecutorServiceMetrics.monitor(
                    meterRegistry,
                    Executors.newSingleThreadExecutor(
                            new DefaultThreadFactory("zookeeper-leader-selector", true)),
                    "zkLeaderSelector");

            leaderIdObservable = true;
            leaderSelector = new LeaderSelector(curator, absolutePath(LEADER_PATH),
                                                leaderSelectorExecutor, oldLogRemover);
            // Store the replica ID in the leader node so that other replicas can tell who the leader is.
            leaderSelector.setId(String.valueOf(replicaId()));
            leaderSelector.start();

            if (onTakeZoneLeadership != null) {
                // Start the zone leader selection.
                zonePluginsRunner = new ZoneLeaderPluginsRunner();
                zoneLeaderSelectorExecutor = ExecutorServiceMetrics.monitor(
                        meterRegistry,
                        Executors.newSingleThreadExecutor(
                                new DefaultThreadFactory("zookeeper-zone-leader-selector", true)),
                        "zkZoneLeaderSelector");

                assert zone != null;
                zoneLeaderSelector = new LeaderSelector(curator, absolutePath(LEADER_PATH, zone),
                                                        zoneLeaderSelectorExecutor, zonePluginsRunner);
                zoneLeaderSelector.setId(String.valueOf(replicaId()));
                zoneLeaderSelector.start();
            }

            final ScheduledExecutorService leaderIdUpdater = Executors.newSingleThreadScheduledExecutor(
                    new DefaultThreadFactory("zookeeper-leader-id-updater", true));
            leaderIdUpdater.scheduleWithFixedDelay(this::updateLeaderIds, 0, leaderIdUpdateIntervalMillis,
                                                   TimeUnit.MILLISECONDS);
            this.leaderIdUpdater = leaderIdUpdater;

            // Start the delegate.
            // The delegate is StandaloneCommandExecutor, which will be quite fast to start.
            delegate.start().get();

            // Get the command executor threads ready.
            final ThreadPoolExecutor executor = new ThreadPoolExecutor(
                    cfg.numWorkers(), cfg.numWorkers(),
                    // TODO(minwoox): Use LinkedTransferQueue when we upgrade to JDK 21.
                    60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                    new DefaultThreadFactory("zookeeper-command-executor", true));
            executor.allowCoreThreadTimeOut(true);

            this.executor = ExecutorServiceMetrics.monitor(meterRegistry, executor, "zkCommandExecutor");
            canReplicate = true;
        } catch (InterruptedException | ReplicationException e) {
            throw e;
        } catch (Exception e) {
            throw new ReplicationException(e);
        } finally {
            starting = false;
        }
    }

    @VisibleForTesting
    static void configureClientMaxBuffer(ZKClientConfig config, int maximumLogCount,
                                         int minimumPacketLength, int headroomPercentage) {
        if (maximumLogCount == Integer.MAX_VALUE || config.getProperty(ZKConfig.JUTE_MAXBUFFER) != null) {
            return;
        }
        checkArgument(headroomPercentage >= 0 && headroomPercentage <= 100,
                      "headroomPercentage: %s (expected: 0-100)", headroomPercentage);

        // Curator uses getChildren2: reply header (16), child count (4), Stat (68), and
        // a length prefix (4) plus ten ASCII digits per child. The packet length prefix is excluded.
        final long estimatedResponseSize = 88L + 14L * maximumLogCount;
        // Reserve headroom for concurrent writes which may exceed maximumLogCount
        final long maxBufferSize = Math.max(minimumPacketLength,
                                           estimatedResponseSize +
                                           estimatedResponseSize * headroomPercentage / 100);
        checkArgument(maxBufferSize <= Integer.MAX_VALUE,
                      "maximumLogCount is too large: %s", maximumLogCount);
        config.setProperty(ZKConfig.JUTE_MAXBUFFER, Long.toString(maxBufferSize));
    }

    /**
     * Rejects startup when {@code last_revision} is non-initial but ZooKeeper has no command logs.
     */
    private void validateZooKeeperLogsAndRevision() throws Exception {
        if (lastReplayedRevision == -1) {
            return;
        }

        // Normal log cleanup retains at least one child because maxLogCount is always positive.
        final Stat logStat = curator.checkExists().forPath(absolutePath(LOG_PATH));
        if (logStat == null || logStat.getNumChildren() == 0) {
            throw new ReplicationException(
                    "ZooKeeper command history is empty but " + revisionFile +
                    " contains a non-initial checkpoint: " + lastReplayedRevision);
        }
    }

    private EmbeddedZooKeeper startZooKeeper() throws Exception {
        logger.info("Starting the ZooKeeper peer ({}) ..", cfg.serverId());
        EmbeddedZooKeeper peer = null;
        boolean success = false;
        try {
            final Properties zkProps = new Properties();

            // Set the properties.
            copyZkProperty(zkProps, "initLimit", "5");
            copyZkProperty(zkProps, "syncLimit", "10");
            copyZkProperty(zkProps, "tickTime", "3000");
            copyZkProperty(zkProps, "syncEnabled", "true");
            copyZkProperty(zkProps, "autopurge.snapRetainCount", "3");
            copyZkProperty(zkProps, "autopurge.purgeInterval", "1");
            copyZkProperty(zkProps, "quorumListenOnAllIPs", "false");

            // Set the properties that must be set in System properties.
            System.setProperty("zookeeper.fsync.warningthresholdms",
                               cfg.additionalProperties().getOrDefault("fsync.warningthresholdms", "1000"));

            // Set the data directories.
            zkProps.setProperty("dataDir", zkDataDir.getPath());
            zkProps.setProperty("dataLogDir", zkLogDir.getPath());
            zkDataDir.mkdirs();
            zkLogDir.mkdirs();

            // Generate the myid file in.
            try (FileOutputStream out = new FileOutputStream(new File(zkDataDir, "myid"))) {
                out.write((cfg.serverId() + "\n").getBytes(StandardCharsets.US_ASCII));
            }

            // Generate the jaas.conf and configure system properties to enable SASL authentication
            // for server, client, quorum server and quorum learner.
            final File jaasConfFile = new File(zkDataDir, "jaas.conf");
            try (FileOutputStream out = new FileOutputStream(jaasConfFile)) {
                final StringBuilder buf = new StringBuilder();
                final String newline = System.lineSeparator();
                final String escapedSecret = jaasValueEscaper.escape(cfg.secret());
                ImmutableList.of("Server", EmbeddedZooKeeper.SASL_SERVER_LOGIN_CONTEXT).forEach(name -> {
                    buf.append(name).append(" {").append(newline);
                    buf.append(DigestLoginModule.class.getName()).append(" required").append(newline);
                    buf.append("user_super=\"").append(escapedSecret).append("\";").append(newline);
                    buf.append("};").append(newline);
                });
                ImmutableList.of("Client", EmbeddedZooKeeper.SASL_LEARNER_LOGIN_CONTEXT).forEach(name -> {
                    buf.append(name).append(" {").append(newline);
                    buf.append(DigestLoginModule.class.getName()).append(" required").append(newline);
                    buf.append("username=\"super\"").append(newline);
                    buf.append("password=\"").append(escapedSecret).append("\";").append(newline);
                    buf.append("};").append(newline);
                });
                out.write(buf.toString().getBytes());
            }
            System.setProperty("java.security.auth.login.config", jaasConfFile.getAbsolutePath());
            System.setProperty("zookeeper.authProvider.1", SASLAuthenticationProvider.class.getName());

            // Set the client port, which is unused.
            zkProps.setProperty("clientPort", String.valueOf(cfg.serverConfig().clientPort()));

            final Map<Integer, ZooKeeperServerConfig> servers = cfg.servers();
            // Add replicas.
            boolean hasGroupId = false;
            for (Entry<Integer, ZooKeeperServerConfig> entry : servers.entrySet()) {
                final ZooKeeperServerConfig serverConfig = entry.getValue();
                zkProps.setProperty(
                        "server." + entry.getKey(),
                        serverConfig.host() + ':' + serverConfig.quorumPort() + ':' +
                        serverConfig.electionPort() + ":participant");

                if (!hasGroupId && serverConfig.groupId() != null) {
                    hasGroupId = true;
                }
            }

            // Add groups if exists
            if (hasGroupId) {
                final ImmutableMultimap.Builder<Integer, Integer> groupBuilder = ImmutableMultimap.builder();
                boolean isHierarchical = true;
                for (Entry<Integer, ZooKeeperServerConfig> entry : servers.entrySet()) {
                    final Integer groupId = entry.getValue().groupId();
                    if (groupId == null) {
                        isHierarchical = false;
                        final List<ZooKeeperServerConfig> noGroupIds =
                                servers.values().stream()
                                       .filter(serverConfig -> serverConfig.groupId() == null)
                                       .collect(toImmutableList());
                        logger.warn("Hierarchical quorums are disabled. 'groupId' are missing in {}",
                                    noGroupIds);
                        break;
                    } else {
                        groupBuilder.put(groupId, entry.getKey());
                    }
                }
                if (isHierarchical) {
                    groupBuilder.build().asMap().forEach((groupId, serverIds) -> {
                        // e.g. group.1=1:2:3
                        zkProps.setProperty("group." + groupId, colonJoiner.join(serverIds));
                    });
                    servers.forEach((serverId, serverConfig) -> {
                        // e.g. weight.1=1
                        zkProps.setProperty("weight." + serverId, String.valueOf(serverConfig.weight()));
                    });
                }
            }

            // Disable Jetty-based admin server.
            zkProps.setProperty("admin.enableServer", "false");

            zkConfFile.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(zkConfFile)) {
                zkProps.store(out, null);
            }

            final QuorumPeerConfig zkCfg = new QuorumPeerConfig();
            zkCfg.parse(zkConfFile.getPath());

            peer = new EmbeddedZooKeeper(zkCfg, meterRegistry);
            peer.start();

            // Wait until the ZooKeeper joins the cluster.
            for (;;) {
                final ServerState state = peer.getPeerState();
                if (state == ServerState.FOLLOWING || state == ServerState.LEADING) {
                    break;
                }

                if (isStopping()) {
                    throw new InterruptedException("Stop requested before joining the cluster");
                }

                logger.info("Waiting for the ZooKeeper peer ({}) to join the cluster ..", peer.getId());
                Thread.sleep(1000);
            }

            if (peer.getId() == peer.getCurrentVote().getId()) {
                logger.info("The ZooKeeper peer ({}) has joined the cluster as a leader.", peer.getId());
            } else {
                logger.info("The ZooKeeper peer ({}) has joined the cluster, following {}.",
                            peer.getId(), peer.getCurrentVote().getId());
            }

            success = true;
            return peer;
        } finally {
            if (!success && peer != null) {
                try {
                    peer.shutdown();
                } catch (Exception e) {
                    logger.warn("Failed to shutdown the failed ZooKeeper peer: {}", e.getMessage(), e);
                }
            }
        }
    }

    private void copyZkProperty(Properties zkProps, String key, String defaultValue) {
        zkProps.setProperty(key, cfg.additionalProperties().getOrDefault(key, defaultValue));
    }

    @VisibleForTesting
    void onConnectionStateChanged(ConnectionState newState) {
        if (newState.isConnected()) {
            leaderIdObservable = true;
            // The leader may have been changed while disconnected.
            updateLeaderIdsLater();
        } else {
            // SUSPENDED or LOST. An update in progress, if any, will keep retrying until reconnected,
            // so mark the leader as unknown here and discard its result.
            synchronized (leaderIdLock) {
                leaderIdGeneration++;
                leaderIdObservable = false;
                leaderId = -1;
                zoneLeaderId = -1;
            }
        }
    }

    private void updateLeaderIdsLater() {
        final ScheduledExecutorService leaderIdUpdater = this.leaderIdUpdater;
        if (leaderIdUpdater == null) {
            return;
        }
        if (!leaderIdUpdatePending.compareAndSet(false, true)) {
            // An update is already scheduled; do not pile up the updates while ZooKeeper is unavailable.
            return;
        }
        try {
            leaderIdUpdater.execute(this::updateLeaderIds);
        } catch (RejectedExecutionException ignored) {
            // Stopped.
            leaderIdUpdatePending.set(false);
        }
    }

    private void updateLeaderIds() {
        leaderIdUpdatePending.set(false);
        updateLeaderId(leaderSelector, false, "leader");
        final LeaderSelector zoneLeaderSelector = this.zoneLeaderSelector;
        if (zoneLeaderSelector != null) {
            updateLeaderId(zoneLeaderSelector, true, "zone " + zone + " leader");
        }
    }

    @VisibleForTesting
    void updateLeaderId(LeaderSelector selector, boolean zoneLeader, String name) {
        final long generation = leaderIdGeneration();
        // Look up outside the lock because it may block while the connection is lost.
        final int newLeaderId = observeLeaderId(selector, name);
        publishLeaderId(generation, zoneLeader, newLeaderId, selector, name);
    }

    private long leaderIdGeneration() {
        synchronized (leaderIdLock) {
            return leaderIdGeneration;
        }
    }

    /**
     * Updates the observed leader ID with the result of a lookup which started at the specified
     * {@code generation}. The result is discarded if the connection to ZooKeeper has been lost since then.
     */
    private void publishLeaderId(long generation, boolean zoneLeader, int newLeaderId,
                                 LeaderSelector selector, String name) {
        final int oldLeaderId;
        synchronized (leaderIdLock) {
            if (generation != leaderIdGeneration) {
                // The result may be stale. The lookup after reconnection will update it.
                return;
            }
            if (zoneLeader) {
                oldLeaderId = zoneLeaderId;
                zoneLeaderId = newLeaderId;
            } else {
                oldLeaderId = leaderId;
                leaderId = newLeaderId;
            }
        }
        if (newLeaderId != oldLeaderId) {
            logger.info("The {} has been changed from {} to {} (replica: {}, participants: {})",
                        name, oldLeaderId, newLeaderId, replicaId(), participants(selector));
        }
    }

    /**
     * Returns the ID of the replica which is the leader of the specified {@link LeaderSelector},
     * or {@code -1} if unknown.
     */
    private int observeLeaderId(LeaderSelector selector, String name) {
        try {
            return participantId(selector.getLeader());
        } catch (InterruptedException e) {
            // Stopping.
            Thread.currentThread().interrupt();
            return -1;
        } catch (Exception e) {
            logger.debug("Failed to get the {} (replica: {})", name, replicaId(), e);
            return -1;
        }
    }

    /**
     * Returns the participants of the specified {@link LeaderSelector} for logging.
     * The first element is the leader and the rest are in the order they will receive the leadership.
     */
    private static Object participants(LeaderSelector selector) {
        try {
            return selector.getParticipants();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            logger.debug("Failed to get the participants", e);
            return "unknown";
        }
    }

    @VisibleForTesting
    static int participantId(Participant participant) {
        if (!participant.isLeader()) {
            // No leader.
            return -1;
        }
        try {
            return Integer.parseInt(participant.getId());
        } catch (NumberFormatException e) {
            // A replica of an older version which does not store its ID in the leader node.
            return -1;
        }
    }

    private void stopLater() {
        // Stop from other thread so that it does not get stuck
        // when this method runs on an executor thread.
        ForkJoinPool.commonPool().execute(this::stop);
    }

    @Override
    protected void doStop(@Nullable Runnable onReleaseLeadership,
                          @Nullable Runnable onReleaseZoneLeadership) throws Exception {
        canReplicate = false;
        // Stop accepting new replay logs.
        listenerInfo = null;

        final ScheduledExecutorService leaderIdUpdater = this.leaderIdUpdater;
        if (leaderIdUpdater != null) {
            // Interrupt the update in progress, if any, because it may be waiting for ZooKeeper.
            leaderIdUpdater.shutdownNow();
        }

        logger.info("Stopping the worker threads");
        boolean interrupted = shutdown(executor);
        logger.info("Stopped the worker threads");

        try {
            // A replay holds this monitor until it records its progress; close() would interrupt it.
            logger.info("Waiting for an in-flight replay to finish");
            synchronized (this) {
                logger.info("No replay in flight; last replayed revision: {}", lastReplayedRevision);
                logger.info("Stopping the delegate command executor");
                delegate.stop();
            }
            logger.info("Stopped the delegate command executor");
        } catch (Exception e) {
            logger.warn("Failed to stop the delegate command executor {}: {}", delegate, e.getMessage(), e);
        } finally {
            retryPolicy = RETRY_POLICY_NEVER;
            try {
                if (leaderSelector != null) {
                    logger.info("Closing the leader selector");
                    leaderSelector.close();
                    interrupted |= shutdown(leaderSelectorExecutor);
                    logger.info("Closed the leader selector");
                }
            } catch (Exception e) {
                logger.warn("Failed to close the leader selector: {}", e.getMessage(), e);
            } finally {
                try {
                    if (zoneLeaderSelector != null) {
                        logger.info("Closing the zone {} leader selector", zone);
                        zoneLeaderSelector.close();
                        interrupted |= shutdown(zoneLeaderSelectorExecutor);
                        logger.info("Closed the zone {} leader selector", zone);
                    }
                } catch (Exception e) {
                    logger.warn("Failed to close the zone {} leader selector: {}", zone, e.getMessage(), e);
                } finally {
                    try {
                        if (logWatcher != null) {
                            logger.info("Closing the log watcher");
                            logWatcher.close();
                            interrupted |= shutdown(logWatcherExecutor);
                            logger.info("Closed the log watcher");
                        }
                    } catch (Exception e) {
                        logger.warn("Failed to close the log watcher: {}", e.getMessage(), e);
                    } finally {
                        try {
                            if (curator != null) {
                                logger.info("Closing the Curator framework");
                                curator.close();
                                logger.info("Closed the Curator framework");
                            }
                        } catch (Exception e) {
                            logger.warn("Failed to close the Curator framework: {}", e.getMessage(), e);
                        } finally {
                            // Cached locks are bound to the Curator client that was just closed.
                            mutexMap.clear();
                            interrupted |= shutdown(leaderIdUpdater);
                            leaderIdObservable = false;
                            leaderId = -1;
                            zoneLeaderId = -1;
                            try {
                                if (quorumPeer != null) {
                                    final long peerId = quorumPeer.getId();
                                    logger.info("Shutting down the ZooKeeper peer ({})", peerId);
                                    quorumPeer.shutdown();
                                    logger.info("Shut down the ZooKeeper peer ({})", peerId);
                                }
                            } catch (Exception e) {
                                logger.warn("Failed to shut down the ZooKeeper peer: {}", e.getMessage(), e);
                            } finally {
                                if (interrupted) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean shutdown(@Nullable ExecutorService executor) {
        if (executor == null) {
            return false;
        }

        boolean interrupted = false;
        while (!executor.isTerminated()) {
            executor.shutdown();
            try {
                executor.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // Interrupt later.
                interrupted = true;
            }
        }
        return interrupted;
    }

    private long getLastReplayedRevision() throws Exception {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(revisionFile)))) {
            final String l = br.readLine();
            if (l == null) {
                return -1;
            }
            return Long.parseLong(l.trim());
        } catch (FileNotFoundException ignored) {
            return -1;
        }
    }

    private void updateLastReplayedRevision(long lastReplayedRevision) throws Exception {
        boolean success = false;
        try (FileOutputStream fos = new FileOutputStream(revisionFile)) {
            fos.write(String.valueOf(lastReplayedRevision).getBytes(StandardCharsets.UTF_8));
            success = true;
        } finally {
            if (success) {
                logger.info("Updated lastReplayedRevision to: {}", lastReplayedRevision);
            } else {
                logger.error("Failed to update lastReplayedRevision to: {}", lastReplayedRevision);
            }
        }
    }

    // force keeps origination-path replay running during shutdown; childEvent replay stops.
    private synchronized void replayLogs(long targetRevision, boolean force) {
        if (!force && listenerInfo == null) {
            return;
        }

        if (targetRevision <= lastReplayedRevision) {
            return;
        }

        long nextRevision = lastReplayedRevision + 1;
        for (;;) {
            if (!force && !canReplicate) {
                break;
            }
            ReplicationLog<?> l = null;
            try {
                l = loadLog(nextRevision);
                final Command<?> command = l.command();
                final Object expectedResult = l.result();
                // An interrupt here would split the local apply from updateLastReplayedRevision() below.
                final Object actualResult =
                        Uninterruptibles.getUninterruptibly(delegate.execute(REPLAY_CONTEXT, command));

                if (!Objects.equals(expectedResult, actualResult)) {
                    throw new ReplicationException(
                            "mismatching replay result at revision " + nextRevision +
                            ": " + actualResult + " (expected: " + expectedResult +
                            ", command: " + command + ')');
                }

                updateLastReplayedRevision(nextRevision);
                lastReplayedRevision = nextRevision;
                if (command instanceof UpdateServerStatusCommand) {
                    updateZkCommandStatusLater((UpdateServerStatusCommand) command);
                }
                if (nextRevision == targetRevision) {
                    break;
                } else {
                    nextRevision++;
                }
            } catch (Throwable t) {
                if (l != null) {
                    logger.error(
                            "Failed to replay a log at revision {}; entering read-only mode. replay log: {}",
                            nextRevision, l, t);
                } else {
                    logger.error("Failed to replay a log at revision {}; entering read-only mode.",
                                 nextRevision, t);
                }

                stopLater();

                if (t instanceof ReplicationException) {
                    throw (ReplicationException) t;
                }
                final StringBuilder sb = new StringBuilder();
                sb.append("failed to replay a log at revision " + nextRevision);
                if (l != null) {
                    sb.append(". replay log: ").append(l);
                }
                throw new ReplicationException(sb.toString(), t);
            }
        }
    }

    private void updateZkCommandStatusLater(UpdateServerStatusCommand command) {
        canReplicate = command.serverStatus().replicating();
        // Use a separate executor since executorStatusManager.updateStatus() may stop the executor that calls
        // this method.
        if (!canReplicate) {
            ForkJoinPool.commonPool().execute(() -> {
                statusManager().updateStatus(command);
            });
        } else {
            statusManager().updateStatus(command);
        }
    }

    @Override
    public void childEvent(CuratorFramework unused, PathChildrenCacheEvent event) throws Exception {
        if (event.getType() != PathChildrenCacheEvent.Type.CHILD_ADDED) {
            return;
        }

        final long lastKnownRevision = revisionFromPath(event.getData().getPath());
        try {
            replayLogs(lastKnownRevision, false);
        } catch (ReplicationException ignored) {
            // replayLogs() logs and handles the exception already, so we just bail out here.
            return;
        }

        oldLogRemover.touch();
    }

    private SafeCloseable safeLock(Command<?> command, ReplicationTimings timings) {
        final long startTime = System.nanoTime();
        timings.startLockAcquisition(startTime);
        final long lockTimeoutNanos = this.lockTimeoutNanos;
        final String executionPath = command.executionPath();
        final InterProcessMutex mtx = mutexMap.computeIfAbsent(
                executionPath, k -> new InterProcessMutex(curator, absolutePath(LOCK_PATH, k)));

        boolean lockAcquired = false;
        Throwable cause = null;
        try {
            // Retry up to 1 minute, to minimize the chance of going read-only.
            long remainingTimeNanos = lockTimeoutNanos;
            final long deadlineNanos = startTime + remainingTimeNanos;
            for (;;) {
                try {
                    if (mtx.acquire(remainingTimeNanos, TimeUnit.NANOSECONDS)) {
                        lockAcquired = true;
                        break;
                    }
                } catch (NullPointerException e) {
                    // We're not sure why this happens, but we're retrying to recover from it.
                    logger.warn("Unexpected NPE from Curator while acquiring a lock for {} (command: {}):",
                                executionPath, command, e);
                }

                // Give up if timed out already or will time out after sleeping.
                final long sleepTimeNanos = TimeUnit.MILLISECONDS.toNanos(500);
                remainingTimeNanos = deadlineNanos - System.nanoTime();
                if (remainingTimeNanos <= sleepTimeNanos) {
                    break;
                }

                // Sleep for a bit to avoid high CPU usage.
                Uninterruptibles.sleepUninterruptibly(sleepTimeNanos, TimeUnit.NANOSECONDS);
                remainingTimeNanos -= sleepTimeNanos;
            }
        } catch (Throwable e) {
            cause = e;
        }

        timings.endLockAcquisition(lockAcquired);

        if (!lockAcquired) {
            if (cause != null) {
                logger.error("Failed to acquire a lock for {} (command: {}); entering read-only mode",
                             executionPath, command, cause);
                stopLater();
                throw new ReplicationException("failed to acquire a lock for " + executionPath, cause);
            } else {
                logger.warn("Failed to acquire a lock for {} in time (command: {})", executionPath, command);
                throw new LockAcquireTimeoutException(
                        "failed to acquire a lock for " + executionPath + " in time");
            }
        }

        return () -> safeRelease(mtx, timings);
    }

    private static void safeRelease(InterProcessMutex mtx, ReplicationTimings timings) {
        try {
            timings.startLockRelease();
            mtx.release();
        } catch (Exception ignored) {
            // Ignore.
        } finally {
            timings.endLockRelease();
        }
    }

    private static String path(String... pathElements) {
        final StringBuilder sb = new StringBuilder();
        for (String path : pathElements) {
            if (path.startsWith("/")) { //remove starting "/"
                path = path.substring(1);
            }

            if (path.endsWith("/")) { //remove trailing "/"
                path = path.substring(0, path.length() - 1);
            }
            if (!path.isEmpty()) {
                sb.append('/');
                sb.append(path);
            }
        }
        return sb.toString();
    }

    private static String absolutePath(String... pathElements) {
        if (pathElements.length == 0) {
            return PATH_PREFIX;
        }
        return path(PATH_PREFIX, path(pathElements));
    }

    private long storeLog(ReplicationLog<?> log) {
        try {
            byte[] bytes = Jackson.writeValueAsBytes(log);
            assert bytes.length > 0;
            bytes = Zstd.compress(bytes);

            final LogMeta logMeta = new LogMeta(log.replicaId(), clock.millis(), bytes.length,
                                                true, null);

            final int count = (bytes.length + MAX_BYTES - 1) / MAX_BYTES;
            for (int i = 0; i < count; ++i) {
                final int start = i * MAX_BYTES;
                final int end = Math.min((i + 1) * MAX_BYTES, bytes.length);
                final byte[] b = Arrays.copyOfRange(bytes, start, end);
                final String blockPath = curator.create()
                                                .withMode(CreateMode.PERSISTENT_SEQUENTIAL)
                                                .forPath(absolutePath(LOG_BLOCK_PATH) + '/', b);
                final long blockId = revisionFromPath(blockPath);
                logMeta.appendBlock(blockId);
            }

            final byte[] logMetaBytes = Jackson.writeValueAsBytes(logMeta);
            final long revision;
            // Create the log, fill any lower-numbered gap, then mark it replayed, all under one monitor.
            synchronized (this) {
                final String logPath =
                        curator.create().withMode(CreateMode.PERSISTENT_SEQUENTIAL)
                               .forPath(absolutePath(LOG_PATH) + '/', logMetaBytes);
                revision = revisionFromPath(logPath);

                replayLogs(revision - 1, true);
                updateLastReplayedRevision(revision);
                lastReplayedRevision = revision;
            }
            return revision;
        } catch (Exception e) {
            logger.error("Failed to store a log; entering read-only mode: {}", log, e);
            stopLater();
            throw new ReplicationException("failed to store a log: " + log, e);
        }
    }

    @VisibleForTesting
    ReplicationLog<?> loadLog(long revision) {
        try {
            createParentNodes();

            final String logPath = absolutePath(LOG_PATH) + '/' + pathFromRevision(revision);

            final LogMeta logMeta = Jackson.readValue(curator.getData().forPath(logPath), LogMeta.class);

            byte[] bytes = new byte[logMeta.size()];
            int offset = 0;
            for (long blockId : logMeta.blocks()) {
                final String blockPath = absolutePath(LOG_BLOCK_PATH) + '/' + pathFromRevision(blockId);
                final byte[] b = curator.getData().forPath(blockPath);
                System.arraycopy(b, 0, bytes, offset, b.length);
                offset += b.length;
            }
            assert logMeta.size() == offset;

            final Boolean compressed = logMeta.compressed();
            if (Boolean.TRUE.equals(compressed)) {
                bytes = Zstd.decompress(bytes);
            }
            return Jackson.readValue(bytes, ReplicationLog.class);
        } catch (Exception e) {
            logger.error("Failed to load a log at revision {}; entering read-only mode", revision, e);
            stopLater();
            throw new ReplicationException("failed to load a log at revision " + revision, e);
        }
    }

    private static long revisionFromPath(String path) {
        final String[] s = path.split("/");
        return Long.parseLong(s[s.length - 1]);
    }

    private static String pathFromRevision(long revision) {
        return String.format("%010d", revision);
    }

    private <T> ReplicationTimings newReplicationTimings(Command<T> command) {
        ReplicationMetrics metrics = null;
        if (command instanceof RepositoryCommand) {
            final RepositoryCommand<?> repoCommand = (RepositoryCommand<?>) command;
            final String projectName = repoCommand.projectName();
            metrics = replicationTimings.computeIfAbsent(projectName, key -> {
                return new ReplicationMetrics(meterRegistry, key);
            });
        }
        return ReplicationTimings.of(metrics);
    }

    // Ensure that all logs are replayed, any other logs can not be added before end of this function.
    @Override
    protected <T> CompletableFuture<T> doExecute(ExecutionContext ctx, Command<T> command) throws Exception {
        final CompletableFuture<T> future = new CompletableFuture<>();
        ExecutorService executor = this.executor;
        if (command.type() == CommandType.UPDATE_SERVER_STATUS) {
            if (!((UpdateServerStatusCommand) command).serverStatus().replicating()) {
                // Use a separate executor because `this.executor()` could be stopped while executing
                // the command.
                executor = ForkJoinPool.commonPool();
            }
        }
        final ReplicationTimings timings = newReplicationTimings(command);
        timings.startExecutorSubmit();
        executor.execute(() -> {
            try {
                timings.startExecutorExecution();
                future.complete(blockingExecute(ctx, command, timings));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            } finally {
                timings.record();
                if (logger.isDebugEnabled() && timings != NoopReplicationTimings.INSTANCE) {
                    logger.debug("Elapsed times for {}: {}", command, timings.toText());
                }
            }
        });
        return future;
    }

    private <T> T blockingExecute(ExecutionContext ctx, Command<T> command, ReplicationTimings timings)
            throws Exception {
        createParentNodes();

        try (SafeCloseable ignored = safeLock(command, timings)) {

            // NB: We are sure no other replicas will append the conflicting logs (the commands with the
            //     same execution path) while we hold the lock for the command's execution path.
            //
            //     Other replicas may still append the logs with different execution paths, because, by design,
            //     two commands never conflict with each other if they have different execution paths.

            final List<String> recentRevisions;
            timings.startLogReplay();
            try {
                recentRevisions = curator.getChildren().forPath(absolutePath(LOG_PATH));
                if (!recentRevisions.isEmpty()) {
                    final long lastRevision = recentRevisions.stream().mapToLong(Long::parseLong).max()
                                                             .getAsLong();
                    replayLogs(lastRevision, true);
                }
            } finally {
                timings.endLogReplay();
            }

            if (recentRevisions.size() >= cfg.maximumLogCount()) {
                throw new ReplicationException("ZooKeeper command log write threshold reached " +
                                               "(observed count: " + recentRevisions.size() +
                                               ", maximumLogCount: " + cfg.maximumLogCount() + ')');
            }

            timings.startCommandExecution();
            final T result;
            try {
                result = delegate.execute(ctx, command).get();
            } finally {
                timings.endCommandExecution();
            }

            timings.startLogStore();
            final long revision;
            final ReplicationLog<?> log;
            try {
                final Command<?> maybeUnwrapped = unwrapForcePush(command);
                if (maybeUnwrapped instanceof NormalizableCommit) {
                    final NormalizableCommit normalizingPushCommand = (NormalizableCommit) maybeUnwrapped;
                    assert result instanceof CommitResult : result;
                    final CommitResult commitResult = (CommitResult) result;
                    final Command<Revision> pushAsIsCommand = normalizingPushCommand.asIs(commitResult);
                    log = new ReplicationLog<>(replicaId(),
                                               maybeWrap(command, pushAsIsCommand), commitResult.revision());
                } else {
                    log = new ReplicationLog<>(replicaId(), command, result);
                }

                // Store the command execution log to ZooKeeper.
                revision = storeLog(log);
            } finally {
                timings.endLogStore();
            }

            // Update the ServerStatus to the CommandExecutor after the log is stored.
            if (command.type() == CommandType.UPDATE_SERVER_STATUS) {
                final UpdateServerStatusCommand statusCommand = (UpdateServerStatusCommand) command;
                canReplicate = statusCommand.serverStatus().replicating();
                statusManager().updateStatus(statusCommand);
            }

            logger.debug("logging OK. revision = {}, log = {}", revision, log);
            return result;
        }
    }

    private static Command<?> unwrapForcePush(Command<?> command) {
        if (command.type() == CommandType.FORCE_PUSH) {
            return ((ForcePushCommand<?>) command).delegate();
        }
        return command;
    }

    private static <T> Command<Revision> maybeWrap(Command<T> oldCommand, Command<Revision> pushAsIsCommand) {
        if (oldCommand.type() == CommandType.FORCE_PUSH) {
            return Command.forcePush(pushAsIsCommand);
        }
        return pushAsIsCommand;
    }

    private void createParentNodes() throws Exception {
        if (createdParentNodes) {
            return;
        }

        // Create the zkPath if it does not exist.
        createZkPathIfMissing(absolutePath());
        createZkPathIfMissing(absolutePath(LOG_PATH));
        createZkPathIfMissing(absolutePath(LOG_BLOCK_PATH));
        createZkPathIfMissing(absolutePath(LOCK_PATH));

        createdParentNodes = true;
    }

    private void createZkPathIfMissing(String zkPath) throws Exception {
        try {
            curator.create().forPath(zkPath);
        } catch (KeeperException.NodeExistsException ignored) {
            // Ignore.
        }
    }

    @VisibleForTesting
    public void setLockTimeoutMillis(long lockTimeoutMillis) {
        lockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(lockTimeoutMillis);
    }

    /**
     * Sets the interval of updating the observed leader IDs. Must be called before {@link #start()}.
     */
    @VisibleForTesting
    void setLeaderIdUpdateIntervalMillis(long leaderIdUpdateIntervalMillis) {
        checkArgument(leaderIdUpdateIntervalMillis > 0,
                      "leaderIdUpdateIntervalMillis: %s (expected: > 0)", leaderIdUpdateIntervalMillis);
        this.leaderIdUpdateIntervalMillis = leaderIdUpdateIntervalMillis;
    }
}
