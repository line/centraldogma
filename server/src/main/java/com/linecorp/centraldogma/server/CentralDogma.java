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

package com.linecorp.centraldogma.server;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.linecorp.centraldogma.internal.api.v1.HttpApiV1Constants.API_V0_PATH_PREFIX;
import static com.linecorp.centraldogma.internal.api.v1.HttpApiV1Constants.API_V1_PATH_PREFIX;
import static com.linecorp.centraldogma.internal.api.v1.HttpApiV1Constants.HEALTH_CHECK_PATH;
import static com.linecorp.centraldogma.internal.api.v1.HttpApiV1Constants.METRICS_PATH;
import static com.linecorp.centraldogma.server.ThriftServiceConfigurator.configureThriftService;
import static com.linecorp.centraldogma.server.auth.AuthProvider.LOGIN_API_ROUTES;
import static com.linecorp.centraldogma.server.auth.AuthProvider.LOGIN_PATH;
import static com.linecorp.centraldogma.server.auth.AuthProvider.LOGOUT_API_ROUTES;
import static com.linecorp.centraldogma.server.auth.AuthProvider.LOGOUT_PATH;
import static com.linecorp.centraldogma.server.internal.api.sysadmin.MirrorAccessControlService.MIRROR_ACCESS_CONTROL_PATH;
import static com.linecorp.centraldogma.server.internal.storage.repository.MirrorConverter.MIRROR_PROVIDERS;
import static com.linecorp.centraldogma.server.storage.project.InternalProjectInitializer.INTERNAL_PROJECT_DOGMA;
import static java.util.Objects.requireNonNull;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.common.DependencyInjector;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ServerCacheControl;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.TlsProviderBuilder;
import com.linecorp.armeria.common.encoding.StreamEncoderFactory;
import com.linecorp.armeria.common.metric.MeterIdPrefixFunction;
import com.linecorp.armeria.common.prometheus.PrometheusMeterRegistries;
import com.linecorp.armeria.common.util.EventLoopGroups;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.StartStopSupport;
import com.linecorp.armeria.common.util.SystemInfo;
import com.linecorp.armeria.internal.common.ReflectiveDependencyInjector;
import com.linecorp.armeria.server.AbstractHttpService;
import com.linecorp.armeria.server.ContextPathServicesBuilder;
import com.linecorp.armeria.server.DecoratingServiceBindingBuilder;
import com.linecorp.armeria.server.GracefulShutdown;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.Route;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServerPort;
import com.linecorp.armeria.server.ServerTlsConfig;
import com.linecorp.armeria.server.ServerTlsConfigBuilder;
import com.linecorp.armeria.server.ServiceNaming;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.annotation.JacksonRequestConverterFunction;
import com.linecorp.armeria.server.auth.AuthService;
import com.linecorp.armeria.server.auth.Authorizer;
import com.linecorp.armeria.server.cors.CorsService;
import com.linecorp.armeria.server.cors.CorsServiceBuilder;
import com.linecorp.armeria.server.docs.DocService;
import com.linecorp.armeria.server.encoding.DecodingService;
import com.linecorp.armeria.server.encoding.EncodingService;
import com.linecorp.armeria.server.file.FileService;
import com.linecorp.armeria.server.file.HttpFile;
import com.linecorp.armeria.server.healthcheck.HealthCheckService;
import com.linecorp.armeria.server.healthcheck.SettableHealthChecker;
import com.linecorp.armeria.server.logging.AccessLogWriter;
import com.linecorp.armeria.server.management.ManagementService;
import com.linecorp.armeria.server.metric.MetricCollectingService;
import com.linecorp.armeria.server.prometheus.PrometheusExpositionService;
import com.linecorp.centraldogma.common.ShuttingDownException;
import com.linecorp.centraldogma.internal.CsrfToken;
import com.linecorp.centraldogma.internal.Jackson;
import com.linecorp.centraldogma.internal.thrift.CentralDogmaService;
import com.linecorp.centraldogma.server.auth.AllowedUrisConfig;
import com.linecorp.centraldogma.server.auth.AuthConfig;
import com.linecorp.centraldogma.server.auth.AuthProvider;
import com.linecorp.centraldogma.server.auth.AuthProviderParameters;
import com.linecorp.centraldogma.server.auth.SessionManager;
import com.linecorp.centraldogma.server.command.Command;
import com.linecorp.centraldogma.server.command.CommandExecutor;
import com.linecorp.centraldogma.server.command.StandaloneCommandExecutor;
import com.linecorp.centraldogma.server.internal.admin.auth.AnonymousTokenAuthorizer;
import com.linecorp.centraldogma.server.internal.admin.auth.CachedSessionManager;
import com.linecorp.centraldogma.server.internal.admin.auth.ExpiredSessionDeletingSessionManager;
import com.linecorp.centraldogma.server.internal.admin.auth.FileBasedSessionManager;
import com.linecorp.centraldogma.server.internal.admin.auth.SessionCookieAuthorizer;
import com.linecorp.centraldogma.server.internal.admin.auth.SessionUtil;
import com.linecorp.centraldogma.server.internal.admin.service.DefaultLogoutService;
import com.linecorp.centraldogma.server.internal.admin.service.RepositoryService;
import com.linecorp.centraldogma.server.internal.admin.service.UserService;
import com.linecorp.centraldogma.server.internal.api.ContentServiceV1;
import com.linecorp.centraldogma.server.internal.api.CredentialServiceV1;
import com.linecorp.centraldogma.server.internal.api.GitHttpService;
import com.linecorp.centraldogma.server.internal.api.GlobalRateLimiter;
import com.linecorp.centraldogma.server.internal.api.HttpApiExceptionHandler;
import com.linecorp.centraldogma.server.internal.api.LoggerService;
import com.linecorp.centraldogma.server.internal.api.MetadataApiService;
import com.linecorp.centraldogma.server.internal.api.MirroringServiceV1;
import com.linecorp.centraldogma.server.internal.api.ProjectServiceV1;
import com.linecorp.centraldogma.server.internal.api.RepositoryRateLimiter;
import com.linecorp.centraldogma.server.internal.api.RepositoryServiceV1;
import com.linecorp.centraldogma.server.internal.api.WatchService;
import com.linecorp.centraldogma.server.internal.api.auth.ApplicationCertificateAuthorizer;
import com.linecorp.centraldogma.server.internal.api.auth.ApplicationTokenAuthorizer;
import com.linecorp.centraldogma.server.internal.api.auth.RequiresProjectRoleDecorator.RequiresProjectRoleDecoratorFactory;
import com.linecorp.centraldogma.server.internal.api.auth.RequiresRepositoryRoleDecorator.RequiresRepositoryRoleDecoratorFactory;
import com.linecorp.centraldogma.server.internal.api.converter.HttpApiRequestConverter;
import com.linecorp.centraldogma.server.internal.api.sysadmin.AppIdentityRegistryService;
import com.linecorp.centraldogma.server.internal.api.sysadmin.KeyManagementService;
import com.linecorp.centraldogma.server.internal.api.sysadmin.MirrorAccessControlService;
import com.linecorp.centraldogma.server.internal.api.sysadmin.ServerStatusService;
import com.linecorp.centraldogma.server.internal.api.variable.VariableServiceV1;
import com.linecorp.centraldogma.server.internal.mirror.DefaultMirrorAccessController;
import com.linecorp.centraldogma.server.internal.mirror.DefaultMirroringServicePlugin;
import com.linecorp.centraldogma.server.internal.mirror.MirrorAccessControl;
import com.linecorp.centraldogma.server.internal.mirror.MirrorRunner;
import com.linecorp.centraldogma.server.internal.replication.ZooKeeperCommandExecutor;
import com.linecorp.centraldogma.server.internal.storage.project.DefaultProjectManager;
import com.linecorp.centraldogma.server.internal.storage.project.ProjectApiManager;
import com.linecorp.centraldogma.server.internal.storage.repository.CrudRepository;
import com.linecorp.centraldogma.server.internal.storage.repository.git.GitCrudRepository;
import com.linecorp.centraldogma.server.management.ServerStatus;
import com.linecorp.centraldogma.server.management.ServerStatusManager;
import com.linecorp.centraldogma.server.metadata.MetadataService;
import com.linecorp.centraldogma.server.mirror.MirrorProvider;
import com.linecorp.centraldogma.server.mirror.MirroringServicePluginConfig;
import com.linecorp.centraldogma.server.plugin.AllReplicasPlugin;
import com.linecorp.centraldogma.server.plugin.Plugin;
import com.linecorp.centraldogma.server.plugin.PluginInitContext;
import com.linecorp.centraldogma.server.plugin.PluginTarget;
import com.linecorp.centraldogma.server.storage.encryption.EncryptionStorageManager;
import com.linecorp.centraldogma.server.storage.project.InternalProjectInitializer;
import com.linecorp.centraldogma.server.storage.project.Project;
import com.linecorp.centraldogma.server.storage.project.ProjectManager;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.DiskSpaceMetrics;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadDeadlockMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.FileDescriptorMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.netty.handler.ssl.ClientAuth;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.GlobalEventExecutor;

/**
 * Central Dogma server.
 *
 * @see CentralDogmaBuilder
 */
public class CentralDogma implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(CentralDogma.class);

    private static final boolean GIT_MIRROR_ENABLED;
    private static final boolean LOGBACK_ENABLED;
    private static final boolean THRIFT_FOUND;

    static {
        Jackson.registerModules(new SimpleModule().addSerializer(CacheStats.class, new CacheStatsSerializer()));

        boolean gitMirrorEnabled = false;
        for (MirrorProvider mirrorProvider : MIRROR_PROVIDERS) {
            if ("com.linecorp.centraldogma.server.internal.mirror.GitMirrorProvider"
                    .equals(mirrorProvider.getClass().getName())) {
                gitMirrorEnabled = true;
                break;
            }
        }
        logger.info("Git mirroring: {}",
                    gitMirrorEnabled ? "enabled"
                                     : "disabled ('centraldogma-server-mirror-git' module is not available)");
        GIT_MIRROR_ENABLED = gitMirrorEnabled;

        boolean logbackEnabled = false;
        try {
            final Class<?> loggerContextClass = Class.forName("ch.qos.logback.classic.LoggerContext", true,
                                                              CentralDogma.class.getClassLoader());
            if (loggerContextClass.isInstance(LoggerFactory.getILoggerFactory())) {
                logger.debug("Logback is used as the logging framework.");
                logbackEnabled = true;
            }
        } catch (ClassNotFoundException e) {
            // Logback is not available.
        }
        LOGBACK_ENABLED = logbackEnabled;

        boolean thriftFound = false;
        try {
            Class.forName("org.apache.thrift.TBase", true,
                          CentralDogma.class.getClassLoader());
            thriftFound = true;
        } catch (ClassNotFoundException e) {
            // Thrift is not available.
        }
        THRIFT_FOUND = thriftFound;
        logger.debug("Thrift found: {}", THRIFT_FOUND);
    }

    private static final int DEFAULT_MAX_FRAME_LENGTH = 1024 * 1024; // 1 MiB

    // Keep enough room for its upstream growth while raising the FileService cache-entry limit above Armeria's
    // 64 KiB default. Otherwise heavy Monaco chunks and workers would be re-read from the classpath on every
    // request instead of being served from the in-memory cache.
    static final int WEBAPP_MAX_CACHE_ENTRY_SIZE_BYTES = 2 * 1024 * 1024; // 2 MiB

    /**
     * Creates a new instance from the given configuration file.
     *
     * @throws IOException if failed to load the configuration from the specified file
     */
    public static CentralDogma forConfig(File configFile) throws IOException {
        requireNonNull(configFile, "configFile");
        return new CentralDogma(CentralDogmaConfig.load(configFile), Flags.meterRegistry(), ImmutableList.of());
    }

    private final SettableHealthChecker serverHealth = new SettableHealthChecker(false);
    private final CentralDogmaStartStop startStop;

    private final AtomicInteger numPendingStopRequests = new AtomicInteger();

    private final Map<PluginTarget, PluginGroup> pluginGroups;
    @Nullable
    private final PluginGroup pluginsForAllReplicas;
    @Nullable
    private final PluginGroup pluginsForLeaderOnly;
    @Nullable
    private final PluginGroup pluginsForZoneLeaderOnly;

    private final CentralDogmaConfig cfg;
    @Nullable
    private volatile EncryptionStorageManager encryptionStorageManager;
    @Nullable
    private volatile ProjectManager pm;
    @Nullable
    private volatile Server server;
    @Nullable
    private ExecutorService repositoryWorker;
    @Nullable
    private ScheduledExecutorService purgeWorker;
    @Nullable
    private CommandExecutor executor;
    private final MeterRegistry meterRegistry;
    @Nullable
    MeterRegistry meterRegistryToBeClosed;
    @Nullable
    private SessionManager sessionManager;
    @Nullable
    private ServerStatusManager statusManager;
    @Nullable
    private InternalProjectInitializer projectInitializer;
    @Nullable
    private volatile MirrorRunner mirrorRunner;
    @Nullable
    private volatile DefaultMirrorAccessController mirrorAccessController;

    CentralDogma(CentralDogmaConfig cfg, MeterRegistry meterRegistry, List<Plugin> plugins) {
        this.cfg = requireNonNull(cfg, "cfg");
        pluginGroups = PluginGroup.loadPlugins(CentralDogma.class.getClassLoader(), cfg, plugins);
        pluginsForAllReplicas = pluginGroups.get(PluginTarget.ALL_REPLICAS);
        pluginsForLeaderOnly = pluginGroups.get(PluginTarget.LEADER_ONLY);
        pluginsForZoneLeaderOnly = pluginGroups.get(PluginTarget.ZONE_LEADER_ONLY);
        if (pluginsForZoneLeaderOnly != null) {
            checkState(cfg.zone() != null,
                       "zone must be specified when zone leader plugins are enabled.");
        }
        startStop = new CentralDogmaStartStop(pluginsForAllReplicas);
        this.meterRegistry = meterRegistry;
    }

    /**
     * Returns the configuration of the server.
     *
     * @return the {@link CentralDogmaConfig} instance which is used for configuring this {@link CentralDogma}.
     */
    public CentralDogmaConfig config() {
        return cfg;
    }

    /**
     * Returns the primary port of the server.
     *
     * @return the primary {@link ServerPort} if the server is started. {@link Optional#empty()} otherwise.
     */
    @Nullable
    public ServerPort activePort() {
        final Server server = this.server;
        return server != null ? server.activePort() : null;
    }

    /**
     * Returns the ports of the server.
     *
     * @return the {@link Map} which contains the pairs of local {@link InetSocketAddress} and
     *         {@link ServerPort} is the server is started. {@link Optional#empty()} otherwise.
     */
    public Map<InetSocketAddress, ServerPort> activePorts() {
        final Server server = this.server;
        if (server != null) {
            return server.activePorts();
        } else {
            return Collections.emptyMap();
        }
    }

    /**
     * Returns the {@link ProjectManager} of the server if the server is started.
     * {@code null} is returned, otherwise.
     */
    @Nullable
    public ProjectManager projectManager() {
        return pm;
    }

    /**
     * Returns the {@link EncryptionStorageManager} of the server.
     */
    public EncryptionStorageManager encryptionStorageManager() {
        final EncryptionStorageManager manager = encryptionStorageManager;
        if (manager == null) {
            throw new IllegalStateException("CentralDogma is not started yet.");
        }
        return manager;
    }

    /**
     * Returns the {@link MirroringService} of the server.
     *
     * @return the {@link MirroringService} if the server is started and mirroring is enabled.
     *         {@code null} otherwise.
     */
    @Nullable
    public MirroringService mirroringService() {
        return pluginGroups.values()
                           .stream()
                           .map(group -> {
                               return group.findFirstPlugin(DefaultMirroringServicePlugin.class);
                           })
                           .filter(Objects::nonNull)
                           .findFirst()
                           .map(DefaultMirroringServicePlugin::mirroringService)
                           .orElse(null);
    }

    /**
     * Returns the {@link Plugin}s which have been loaded.
     *
     * @param target the {@link PluginTarget} of the {@link Plugin}s to be returned
     */
    public List<Plugin> plugins(PluginTarget target) {
        requireNonNull(target, "target");
        return pluginGroups.get(target).plugins();
    }

    /**
     * Returns the {@link MeterRegistry} that contains the stats related with the server.
     */
    public Optional<MeterRegistry> meterRegistry() {
        return Optional.ofNullable(meterRegistry);
    }

    /**
     * Starts the server.
     */
    public CompletableFuture<Void> start() {
        return startStop.start(true);
    }

    /**
     * Stops the server. This method does nothing if the server is stopped already.
     */
    public CompletableFuture<Void> stop() {
        serverHealth.setHealthy(false);

        final Optional<GracefulShutdownTimeout> gracefulTimeoutOpt = cfg.gracefulShutdownTimeout();
        if (gracefulTimeoutOpt.isPresent()) {
            try {
                // Sleep 1 second so that clients have some time to redirect traffic according
                // to the health status
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                logger.debug("Interrupted while waiting for quiet period", e);
                Thread.currentThread().interrupt();
            }
        }

        numPendingStopRequests.incrementAndGet();
        return startStop.stop().thenRun(numPendingStopRequests::decrementAndGet);
    }

    @Override
    public void close() {
        startStop.close();
    }

    private boolean doStart() throws Exception {
        boolean success = false;
        ExecutorService repositoryWorker = null;
        ScheduledExecutorService purgeWorker = null;
        EncryptionStorageManager encryptionStorageManager = null;
        ProjectManager pm = null;
        CommandExecutor executor = null;
        Server server = null;
        SessionManager sessionManager = null;
        try {
            logger.info("Starting the Central Dogma ..");

            final ThreadPoolExecutor repositoryWorkerImpl = new ThreadPoolExecutor(
                    cfg.numRepositoryWorkers(), cfg.numRepositoryWorkers(),
                    // TODO(minwoox): Use LinkedTransferQueue when we upgrade to JDK 21.
                    60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                    new DefaultThreadFactory("repository-worker", true));
            repositoryWorkerImpl.allowCoreThreadTimeOut(true);
            repositoryWorker = ExecutorServiceMetrics.monitor(meterRegistry, repositoryWorkerImpl,
                                                              "repositoryWorker");

            logger.info("Starting the project manager: {}", cfg.dataDir());

            purgeWorker = Executors.newSingleThreadScheduledExecutor(
                    new DefaultThreadFactory("purge-worker", true));

            encryptionStorageManager = EncryptionStorageManager.of(cfg);

            final Map<String, List<String>> trustedHostKeys;
            final MirroringServicePluginConfig mirrorPluginCfg =
                    DefaultMirroringServicePlugin.mirrorConfig(cfg);
            trustedHostKeys = mirrorPluginCfg != null ? mirrorPluginCfg.trustedHostKeys()
                                                      : ImmutableMap.of();
            pm = new DefaultProjectManager(cfg.dataDir(), repositoryWorker, purgeWorker,
                                           meterRegistry, cfg.repositoryCacheSpec(), encryptionStorageManager,
                                           trustedHostKeys);

            logger.info("Started the project manager: {}", pm);

            logger.info("Current settings:\n{}", cfg);

            sessionManager = initializeSessionManager();

            logger.info("Starting the command executor ..");
            executor = startCommandExecutor(pm, repositoryWorker, purgeWorker,
                                            meterRegistry, sessionManager, encryptionStorageManager);
            // The projectInitializer is set in startCommandExecutor.
            assert projectInitializer != null;
            if (executor.isWritable()) {
                logger.info("Started the command executor.");
            }

            logger.info("Starting the RPC server.");
            server = startServer(pm, executor, purgeWorker, meterRegistry, sessionManager,
                                 projectInitializer, encryptionStorageManager);
            logger.info("Started the RPC server at: {}", server.activePorts());
            logger.info("Started the Central Dogma successfully.");
            success = true;
        } finally {
            if (success) {
                this.repositoryWorker = repositoryWorker;
                this.purgeWorker = purgeWorker;
                this.encryptionStorageManager = encryptionStorageManager;
                this.pm = pm;
                this.executor = executor;
                this.server = server;
                this.sessionManager = sessionManager;
            } else {
                doStop(server, executor, pm, repositoryWorker, purgeWorker, sessionManager, mirrorRunner,
                       encryptionStorageManager);
            }
        }
        return success;
    }

    @VisibleForTesting
    @Nullable
    CommandExecutor executor() {
        return executor;
    }

    private CommandExecutor startCommandExecutor(
            ProjectManager pm, Executor repositoryWorker,
            ScheduledExecutorService purgeWorker, MeterRegistry meterRegistry,
            @Nullable SessionManager sessionManager, EncryptionStorageManager encryptionStorageManager) {

        final Consumer<CommandExecutor> onTakeLeadership = exec -> {
            if (pluginsForLeaderOnly != null) {
                logger.info("Starting plugins on the leader replica ..");
                pluginsForLeaderOnly
                        .start(cfg, pm, exec, meterRegistry, purgeWorker, projectInitializer,
                               mirrorAccessController)
                        .handle((unused, cause) -> {
                            if (cause == null) {
                                logger.info("Started plugins on the leader replica.");
                            } else {
                                logger.error("Failed to start plugins on the leader replica..", cause);
                            }
                            return null;
                        });
            }
        };

        final Consumer<CommandExecutor> onReleaseLeadership = exec -> {
            if (pluginsForLeaderOnly != null) {
                logger.info("Stopping plugins on the leader replica ..");
                final CompletableFuture<?> future =
                        pluginsForLeaderOnly
                                .stop(cfg, pm, exec, meterRegistry, purgeWorker, projectInitializer,
                                      mirrorAccessController)
                                .handle((unused, cause) -> {
                                    if (cause == null) {
                                        logger.info("Stopped plugins on the leader replica.");
                                    } else {
                                        logger.error("Failed to stop plugins on the leader replica.", cause);
                                    }
                                    return null;
                                });
                try {
                    future.get(60, TimeUnit.SECONDS);
                } catch (Exception e) {
                    logger.warn("Failed to stop plugins on the leader replica in 60 seconds.", e);
                }
            }
        };

        Consumer<CommandExecutor> onTakeZoneLeadership = null;
        Consumer<CommandExecutor> onReleaseZoneLeadership = null;
        // TODO(ikhoon): Deduplicate
        if (pluginsForZoneLeaderOnly != null) {
            assert cfg.zone() != null;
            final String zone = cfg.zone().currentZone();
            onTakeZoneLeadership = exec -> {
                logger.info("Starting plugins on the {} zone leader replica ..", zone);
                pluginsForZoneLeaderOnly
                        .start(cfg, pm, exec, meterRegistry, purgeWorker, projectInitializer,
                               mirrorAccessController)
                        .handle((unused, cause) -> {
                            if (cause == null) {
                                logger.info("Started plugins on the {} zone leader replica.", zone);
                            } else {
                                logger.error("Failed to start plugins on the {} zone leader replica..",
                                             zone, cause);
                            }
                            return null;
                        });
            };
            onReleaseZoneLeadership = exec -> {
                logger.info("Stopping plugins on the {} zone leader replica ..", zone);
                final CompletableFuture<?> future =
                        pluginsForZoneLeaderOnly
                                .stop(cfg, pm, exec, meterRegistry, purgeWorker,
                                      projectInitializer, mirrorAccessController)
                                .handle((unused, cause) -> {
                                    if (cause == null) {
                                        logger.info("Stopped plugins on the {} zone leader replica.", zone);
                                    } else {
                                        logger.error("Failed to stop plugins on the {} zone leader replica.",
                                                     zone, cause);
                                    }
                                    return null;
                                });
                try {
                    future.get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    logger.warn("Failed to stop plugins on the {} zone leader replica in 10 seconds", zone, e);
                }
            };
        }

        statusManager = new ServerStatusManager(cfg.dataDir());
        logger.info("Startup mode: {}", statusManager.serverStatus());
        final CommandExecutor executor;
        final ReplicationMethod replicationMethod = cfg.replicationConfig().method();
        switch (replicationMethod) {
            case ZOOKEEPER:
                executor = newZooKeeperCommandExecutor(pm, repositoryWorker, statusManager, meterRegistry,
                                                       sessionManager, encryptionStorageManager,
                                                       onTakeLeadership, onReleaseLeadership,
                                                       onTakeZoneLeadership, onReleaseZoneLeadership);
                break;
            case NONE:
                logger.info("No replication mechanism specified; entering standalone");
                executor = new StandaloneCommandExecutor(pm, repositoryWorker, statusManager, sessionManager,
                                                         encryptionStorageManager,
                                                         onTakeLeadership, onReleaseLeadership,
                                                         onTakeZoneLeadership, onReleaseZoneLeadership);
                break;
            default:
                throw new Error("unknown replication method: " + replicationMethod);
        }
        projectInitializer = new InternalProjectInitializer(executor, pm, encryptionStorageManager);
        mirrorAccessController = new DefaultMirrorAccessController();

        final ServerStatus initialServerStatus = statusManager.serverStatus();
        executor.setWritable(initialServerStatus.writable());
        if (!initialServerStatus.replicating()) {
            projectInitializer.initializeInReadOnlyMode();
            setMirrorAccessControllerRepository(pm, executor);
            return executor;
        }
        try {
            final CompletableFuture<Void> startFuture = executor.start();
            while (!startFuture.isDone()) {
                if (numPendingStopRequests.get() > 0) {
                    // Stop request has been issued.
                    executor.stop().get();
                    break;
                }

                try {
                    startFuture.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException unused) {
                    // Taking long time ..
                }
            }

            // Trigger the exception if any.
            startFuture.get();
            projectInitializer.initialize();
        } catch (Exception e) {
            logger.warn("Failed to start the command executor. Entering read-only.", e);
            projectInitializer.initializeInReadOnlyMode();
        }
        setMirrorAccessControllerRepository(pm, executor);
        return executor;
    }

    private void setMirrorAccessControllerRepository(ProjectManager pm, CommandExecutor executor) {
        final CrudRepository<MirrorAccessControl> accessControlRepository =
                new GitCrudRepository<>(MirrorAccessControl.class, executor, pm,
                                        INTERNAL_PROJECT_DOGMA, Project.REPO_DOGMA,
                                        MIRROR_ACCESS_CONTROL_PATH);
        mirrorAccessController.setRepository(accessControlRepository);
    }

    @Nullable
    private SessionManager initializeSessionManager() throws Exception {
        final AuthConfig authCfg = cfg.authConfig();
        if (authCfg == null) {
            return null;
        }

        boolean success = false;
        SessionManager manager = null;
        try {
            manager = new FileBasedSessionManager(new File(cfg.dataDir(), "_sessions").toPath(),
                                                  authCfg.sessionValidationSchedule());
            manager = new CachedSessionManager(manager, Caffeine.from(authCfg.sessionCacheSpec()).build());
            manager = new ExpiredSessionDeletingSessionManager(manager);
            success = true;
            return manager;
        } finally {
            if (!success && manager != null) {
                try {
                    // It will eventually close FileBasedSessionManager because the other managers just forward
                    // the close method call to their delegate.
                    manager.close();
                } catch (Exception e) {
                    logger.warn("Failed to close a session manager.", e);
                }
            }
        }
    }

    private Server startServer(ProjectManager pm, CommandExecutor executor,
                               ScheduledExecutorService purgeWorker, MeterRegistry meterRegistry,
                               @Nullable SessionManager sessionManager,
                               InternalProjectInitializer projectInitializer,
                               EncryptionStorageManager encryptionStorageManager) {
        final ServerBuilder sb = Server.builder();
        cfg.ports().forEach(sb::port);

        final boolean needsTls =
                cfg.ports().stream().anyMatch(ServerPort::hasTls) ||
                (cfg.managementConfig() != null && cfg.managementConfig().protocol().isTls());
        final AuthConfig authConfig = cfg.authConfig();
        final boolean mtlsEnabled = authConfig != null && authConfig.mtlsConfig().enabled();

        if (needsTls) {
            try {
                final TlsConfig tlsConfig = cfg.tls();
                if (tlsConfig != null) {
                    final TlsKeyPair tlsKeyPair;
                    try (InputStream keyCertChainInputStream = tlsConfig.keyCertChainInputStream();
                         InputStream keyInputStream = tlsConfig.keyInputStream()) {
                        tlsKeyPair = TlsKeyPair.of(keyInputStream, keyCertChainInputStream);
                    }
                    if (!mtlsEnabled) {
                        sb.tls(tlsKeyPair);
                    } else {
                        final ServerTlsConfigBuilder serverTlsConfigBuilder =
                                ServerTlsConfig.builder().clientAuth(ClientAuth.OPTIONAL);
                        final TlsProviderBuilder tlsProviderBuilder = TlsProvider.builder().keyPair(tlsKeyPair);
                        if (!authConfig.mtlsConfig().caCertificateFiles().isEmpty()) {
                            final List<X509Certificate> caCertificates =
                                    authConfig.mtlsConfig().caCertificates();
                            if (!caCertificates.isEmpty()) {
                                tlsProviderBuilder.trustedCertificates(caCertificates);
                            }
                        }

                        sb.tlsProvider(tlsProviderBuilder.build(), serverTlsConfigBuilder.build());
                    }
                } else {
                    if (mtlsEnabled) {
                        throw new IllegalStateException("mTLS is enabled but TLS key/cert is not configured.");
                    }
                    logger.warn(
                            "Missing TLS configuration. Generating a self-signed certificate for TLS support.");
                    sb.tlsSelfSigned();
                }
            } catch (Exception e) {
                Exceptions.throwUnsafely(e);
            }
        } else if (mtlsEnabled) {
            throw new IllegalStateException("mTLS is enabled but no TLS port is configured.");
        }

        sb.clientAddressSources(cfg.clientAddressSourceList());
        sb.clientAddressTrustedProxyFilter(cfg.trustedProxyAddressPredicate());

        cfg.numWorkers().ifPresent(
                numWorkers -> sb.workerGroup(EventLoopGroups.newEventLoopGroup(numWorkers), true));
        cfg.maxNumConnections().ifPresent(sb::maxNumConnections);
        cfg.idleTimeoutMillis().ifPresent(sb::idleTimeoutMillis);
        cfg.requestTimeoutMillis().ifPresent(sb::requestTimeoutMillis);
        sb.maxRequestLength(cfg.maxFrameLength().orElse(DEFAULT_MAX_FRAME_LENGTH));
        final Optional<GracefulShutdownTimeout> gracefulShutdownTimeout = cfg.gracefulShutdownTimeout();
        final GracefulShutdown gracefulShutdown;
        if (gracefulShutdownTimeout.isPresent()) {
            gracefulShutdown =
                    GracefulShutdown.builder()
                                    .quietPeriodMillis(gracefulShutdownTimeout.get().quietPeriodMillis())
                                    .timeoutMillis(gracefulShutdownTimeout.get().timeoutMillis())
                                    .toExceptionFunction((ctx, req) -> new ShuttingDownException())
                                    .build();
        } else {
            gracefulShutdown = GracefulShutdown.builder()
                                               .toExceptionFunction((ctx, req) -> new ShuttingDownException())
                                               .build();
        }
        sb.gracefulShutdown(gracefulShutdown);

        final MetadataService mds = new MetadataService(pm, executor, projectInitializer);
        final WatchService watchService = new WatchService(meterRegistry);
        final AuthProvider authProvider = createAuthProvider(executor, sessionManager, mds, needsTls,
                                                             mtlsEnabled, encryptionStorageManager);
        final ProjectApiManager projectApiManager =
                new ProjectApiManager(pm, executor, mds, encryptionStorageManager);

        if (cfg.enableThriftService()) {
            if (THRIFT_FOUND) {
                configureThriftService(cfg, sb, projectApiManager, executor, watchService, mds);
            } else {
                logger.warn("Thrift service is enabled in the configuration, but the Thrift library " +
                            "is not found. Skip enabling the Thrift service.");
            }
        }

        sb.service("/title", webAppTitleFile(cfg.webAppTitle(), SystemInfo.hostname()).asService());
        final String configContent = "{\"mtlsEnabled\": " + mtlsEnabled + '}';
        sb.service("/configs", (ctx, req) ->
                HttpResponse.of(HttpStatus.OK, MediaType.JSON, configContent));

        sb.service(HEALTH_CHECK_PATH, HealthCheckService.builder()
                                                        .checkers(serverHealth)
                                                        .build());
        configManagement(sb, config().managementConfig());

        sb.serviceUnder("/docs/",
                        DocService.builder()
                                  .exampleHeaders(CentralDogmaService.class,
                                                  HttpHeaders.of(HttpHeaderNames.AUTHORIZATION,
                                                                 "Bearer " + CsrfToken.ANONYMOUS))
                                  .build());
        final Function<? super HttpService, AuthService> authService =
                authService(authProvider, sessionManager);
        configureHttpApi(sb, projectApiManager, executor, watchService, mds, pm, authProvider, authService,
                         meterRegistry, encryptionStorageManager, sessionManager, needsTls, mtlsEnabled);

        configureMetrics(sb, meterRegistry);
        // Add the CORS service as the last decorator(executed first) so that the CORS service is applied
        // before AuthService.
        configCors(sb, config().corsConfig());

        // Configure access log format.
        final String accessLogFormat = cfg.accessLogFormat();
        if (isNullOrEmpty(accessLogFormat)) {
            sb.accessLogWriter(AccessLogWriter.disabled(), true);
        } else if ("common".equals(accessLogFormat)) {
            sb.accessLogWriter(AccessLogWriter.common(), true);
        } else if ("combined".equals(accessLogFormat)) {
            sb.accessLogWriter(AccessLogWriter.combined(), true);
        } else {
            sb.accessLogFormat(accessLogFormat);
        }

        if (pluginsForAllReplicas != null) {
            final PluginInitContext pluginInitContext =
                    new PluginInitContext(config(), pm, executor, meterRegistry, purgeWorker, sb,
                                          authService, projectInitializer, mirrorAccessController);
            pluginsForAllReplicas.plugins()
                                 .forEach(p -> {
                                     if (!(p instanceof AllReplicasPlugin)) {
                                         return;
                                     }
                                     final AllReplicasPlugin plugin = (AllReplicasPlugin) p;
                                     plugin.init(pluginInitContext);
                                 });
        }
        // Configure the uncaught exception handler just before starting the server so that override the
        // default exception handler set by third-party libraries such as NIOServerCnxnFactory.
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> logger.warn("Uncaught exception: {}", t, e));

        final Server s = sb.build();
        s.start().join();
        return s;
    }

    static HttpFile webAppTitleFile(@Nullable String webAppTitle, String hostname) {
        requireNonNull(hostname, "hostname");
        final Map<String, String> titleAndHostname = ImmutableMap.of(
                "title", firstNonNull(webAppTitle, "Central Dogma at {{hostname}}"),
                "hostname", hostname);

        try {
            final HttpData data = HttpData.ofUtf8(Jackson.writeValueAsString(titleAndHostname));
            return HttpFile.builder(data)
                           .contentType(MediaType.JSON_UTF_8)
                           .cacheControl(ServerCacheControl.REVALIDATED)
                           .build();
        } catch (JsonProcessingException e) {
            throw new Error("Failed to encode the title and hostname:", e);
        }
    }

    @Nullable
    private AuthProvider createAuthProvider(
            CommandExecutor commandExecutor, @Nullable SessionManager sessionManager, MetadataService mds,
            boolean tlsEnabled, boolean mtlsEnabled, EncryptionStorageManager encryptionStorageManager) {
        final AuthConfig authCfg = cfg.authConfig();
        if (authCfg == null) {
            return null;
        }

        checkState(sessionManager != null, "SessionManager is null");
        final BooleanSupplier sessionPropagatorWritableChecker = commandExecutor::isWritable;
        Authorizer<HttpRequest> authorizer = new ApplicationTokenAuthorizer(mds::findTokenBySecret)
                .orElse(new SessionCookieAuthorizer(
                        sessionManager, sessionPropagatorWritableChecker,
                        tlsEnabled, encryptionStorageManager,
                        authCfg.systemAdministrators()));
        if (mtlsEnabled) {
            // Find the certificate lastly because it raises an exception if no certificate
            // is found in the connection.
            authorizer = authorizer.orElse(new ApplicationCertificateAuthorizer(mds::findCertificateById));
        }

        final AuthProviderParameters parameters = new AuthProviderParameters(
                authorizer,
                cfg,
                sessionManager::generateSessionId,
                // Propagate login and logout events to the other replicas.
                session -> commandExecutor.execute(Command.createSession(session)),
                sessionId -> commandExecutor.execute(Command.removeSession(sessionId)),
                sessionPropagatorWritableChecker,
                sessionManager, tlsEnabled,
                encryptionStorageManager);
        return authCfg.factory().create(parameters);
    }

    private CommandExecutor newZooKeeperCommandExecutor(
            ProjectManager pm, Executor repositoryWorker,
            ServerStatusManager serverStatusManager,
            MeterRegistry meterRegistry,
            @Nullable SessionManager sessionManager,
            EncryptionStorageManager encryptionStorageManager,
            @Nullable Consumer<CommandExecutor> onTakeLeadership,
            @Nullable Consumer<CommandExecutor> onReleaseLeadership,
            @Nullable Consumer<CommandExecutor> onTakeZoneLeadership,
            @Nullable Consumer<CommandExecutor> onReleaseZoneLeadership) {
        final ZooKeeperReplicationConfig zkCfg = (ZooKeeperReplicationConfig) cfg.replicationConfig();

        // Delete the old UUID replica ID which is not used anymore.
        final File dataDir = cfg.dataDir();
        new File(dataDir, "replica_id").delete();

        String zone = null;
        if (config().zone() != null) {
            zone = config().zone().currentZone();
        }
        // TODO(trustin): Provide a way to restart/reload the replicator
        //                so that we can recover from ZooKeeper maintenance automatically.
        return new ZooKeeperCommandExecutor(
                zkCfg, dataDir,
                new StandaloneCommandExecutor(pm, repositoryWorker, serverStatusManager, sessionManager,
                                              encryptionStorageManager,
                        /* onTakeLeadership */ null, /* onReleaseLeadership */ null,
                        /* onTakeZoneLeadership */ null, /* onReleaseZoneLeadership */ null),
                meterRegistry, zone,
                onTakeLeadership, onReleaseLeadership,
                onTakeZoneLeadership, onReleaseZoneLeadership);
    }

    private Function<? super HttpService, AuthService> authService(
            @Nullable AuthProvider authProvider, @Nullable SessionManager sessionManager) {
        if (authProvider == null) {
            return AuthService.builder()
                              .add(new AnonymousTokenAuthorizer())
                              .onFailure(new CentralDogmaAuthFailureHandler())
                              .newDecorator();
        }
        final AuthConfig authCfg = cfg.authConfig();
        assert authCfg != null : "authCfg";
        assert sessionManager != null : "sessionManager";
        return AuthService.builder()
                          .add(authProvider.parameters().authorizer())
                          .onFailure(new CentralDogmaAuthFailureHandler())
                          .newDecorator();
    }

    private void configureHttpApi(ServerBuilder sb,
                                  ProjectApiManager projectApiManager, CommandExecutor executor,
                                  WatchService watchService, MetadataService mds,
                                  ProjectManager pm, @Nullable AuthProvider authProvider,
                                  Function<? super HttpService, AuthService> authService,
                                  MeterRegistry meterRegistry,
                                  EncryptionStorageManager encryptionStorageManager,
                                  @Nullable SessionManager sessionManager, boolean needsTls,
                                  boolean mtlsEnabled) {
        final DependencyInjector dependencyInjector = DependencyInjector.ofSingletons(
                // Keep module auto-discovery disabled to preserve null-field compatibility.
                new JacksonRequestConverterFunction(
                        new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)),
                new HttpApiRequestConverter(projectApiManager),
                new RequiresRepositoryRoleDecoratorFactory(mds),
                new RequiresProjectRoleDecoratorFactory(mds),
                new RepositoryRateLimiter(cfg.rateLimiting().repositories(), pm, meterRegistry),
                new GlobalRateLimiter(cfg.rateLimiting().global(), meterRegistry)
        );
        sb.dependencyInjector(dependencyInjector, false)
          // TODO(ikhoon): Consider exposing ReflectiveDependencyInjector as a public API via
          //               DependencyInjector.ofReflective()
          .dependencyInjector(new ReflectiveDependencyInjector(), false);

        // Enable content compression for API responses.
        final Function<? super HttpService, ? extends HttpService> decorator =
                authService.andThen(contentEncodingDecorator());
        for (String path : ImmutableList.of(API_V0_PATH_PREFIX, API_V1_PATH_PREFIX)) {
            final DecoratingServiceBindingBuilder decoratorBuilder =
                    sb.routeDecorator().pathPrefix(path);
            for (Route loginRoute : LOGIN_API_ROUTES) {
                decoratorBuilder.exclude(loginRoute);
            }
            for (Route logoutRoute : LOGOUT_API_ROUTES) {
                decoratorBuilder.exclude(logoutRoute);
            }
            decoratorBuilder.build(decorator);
        }

        assert statusManager != null;
        final ContextPathServicesBuilder apiV1ServiceBuilder = sb.contextPath(API_V1_PATH_PREFIX);
        apiV1ServiceBuilder
                .annotatedService(new ServerStatusService(executor, statusManager))
                .annotatedService(new ProjectServiceV1(projectApiManager, executor))
                .annotatedService(new RepositoryServiceV1(executor, mds, encryptionStorageManager,
                                                          cfg.repositoryStatsWindowHours()))
                .annotatedService(new CredentialServiceV1(projectApiManager, executor))
                .annotatedService(new VariableServiceV1(pm, executor));
        if (LOGBACK_ENABLED) {
            apiV1ServiceBuilder.annotatedService(new LoggerService());
        }

        if (GIT_MIRROR_ENABLED) {
            mirrorRunner = new MirrorRunner(projectApiManager, executor, cfg, meterRegistry,
                                            mirrorAccessController);

            apiV1ServiceBuilder
                    .annotatedService(new MirroringServiceV1(projectApiManager, executor, mirrorRunner, cfg,
                                                             mirrorAccessController))
                    .annotatedService(new MirrorAccessControlService(executor, mirrorAccessController));
        }

        apiV1ServiceBuilder.annotatedService()
                           .defaultServiceNaming(new ServiceNaming() {
                               private final String serviceName = ContentServiceV1.class.getName();
                               private final String watchServiceName =
                                       serviceName.replace("ContentServiceV1", "WatchContentServiceV1");

                               @Override
                               public String serviceName(ServiceRequestContext ctx) {
                                   if (ctx.request().headers().contains(HttpHeaderNames.IF_NONE_MATCH)) {
                                       return watchServiceName;
                                   }
                                   return serviceName;
                               }
                           })
                           .build(new ContentServiceV1(executor, pm, watchService, meterRegistry));

        if (authProvider != null) {
            sb.service("/security_enabled", new AbstractHttpService() {
                @Override
                protected HttpResponse doGet(ServiceRequestContext ctx, HttpRequest req) {
                    return HttpResponse.of(HttpStatus.OK);
                }
            });

            final AuthConfig authCfg = cfg.authConfig();
            assert authCfg != null : "authCfg";
            assert sessionManager != null : "sessionManager";
            apiV1ServiceBuilder
                    .annotatedService(new MetadataApiService(executor, mds, authCfg.loginNameNormalizer()))
                    .annotatedService(new AppIdentityRegistryService(executor, mds, mtlsEnabled));

            // authentication services:
            Optional.ofNullable(authProvider.loginApiService())
                    .ifPresent(login -> LOGIN_API_ROUTES.forEach(mapping -> sb.service(mapping, login)));

            // Provide logout API by default.
            final HttpService logout =
                    Optional.ofNullable(authProvider.logoutApiService())
                            .orElseGet(() -> new DefaultLogoutService(
                                    authProvider.parameters().logoutSessionPropagator(),
                                    authProvider.parameters().sessionPropagatorWritableChecker(),
                                    sessionManager, needsTls, encryptionStorageManager));
            for (Route route : LOGOUT_API_ROUTES) {
                sb.service(route, logout);
            }

            authProvider.moreServices().forEach(sb::service);
        }

        if (encryptionStorageManager.enabled()) {
            apiV1ServiceBuilder.annotatedService(new KeyManagementService(executor, encryptionStorageManager));
        }

        final List<StreamEncoderFactory> gitHttpEncoderFactories = StreamEncoderFactory.all().stream()
                .filter(factory -> cfg.gitHttpEncodings().contains(factory.encodingHeaderValue()))
                .collect(toImmutableList());
        sb.annotatedService()
          .decorator(authService.andThen(contentEncodingDecorator(gitHttpEncoderFactories)))
          .decorator(DecodingService.newDecorator())
          .build(new GitHttpService(projectApiManager));
        sb.annotatedService(API_V0_PATH_PREFIX, new UserService(sessionManager, needsTls, executor,
                                                                authProvider, encryptionStorageManager));

        if (cfg.isWebAppEnabled()) {
            sb.annotatedService(API_V0_PATH_PREFIX, new RepositoryService(projectApiManager, executor));

            if (authProvider != null) {
                // Will redirect to /web/auth/login by default.
                final AllowedUrisConfig allowedUrisConfig = AllowedUrisConfig.of(config().corsConfig());
                sb.service(LOGIN_PATH, authProvider.webLoginService(allowedUrisConfig));
                // Will redirect to /web/auth/logout by default.
                sb.service(LOGOUT_PATH, authProvider.webLogoutService(allowedUrisConfig));
            }

            // If the index.html is just returned, Next.js will handle the all remaining process such as
            // fetching resources and routes to the target pages.
            sb.serviceUnder("/app", HttpFile.of(CentralDogma.class.getClassLoader(),
                                                "com/linecorp/centraldogma/webapp/index.html")
                                            .asService());
            // Serve all web resources except for '/app'.
            sb.route()
              .pathPrefix("/")
              .exclude("prefix:/app")
              .exclude("prefix:/api")
              .build(FileService.builder(CentralDogma.class.getClassLoader(),
                                         "com/linecorp/centraldogma/webapp")
                                .cacheControl(ServerCacheControl.REVALIDATED)
                                .autoDecompress(true)
                                .serveCompressedFiles(true)
                                .maxCacheEntrySizeBytes(WEBAPP_MAX_CACHE_ENTRY_SIZE_BYTES)
                                .fallbackFileExtensions("html")
                                .build());
        }

        sb.errorHandler(new HttpApiExceptionHandler());
    }

    private static void configCors(ServerBuilder sb, @Nullable CorsConfig corsConfig) {
        if (corsConfig == null) {
            return;
        }

        final CorsServiceBuilder builder = CorsService.builder(corsConfig.allowedOrigins())
                                                      .allowRequestMethods(HttpMethod.knownMethods())
                                                      .allowAllRequestHeaders(true)
                                                      .maxAge(corsConfig.maxAgeSeconds());
        if (!corsConfig.allowedOrigins().contains("*")) {
            // Expose the CSRF token header only when the allowed origins are restricted.
            builder.exposeHeaders(SessionUtil.X_CSRF_TOKEN)
                   .allowCredentials();
        }

        sb.decorator(builder.newDecorator());
    }

    private static void configManagement(ServerBuilder sb, @Nullable ManagementConfig managementConfig) {
        if (managementConfig == null) {
            return;
        }

        // curl -L https://<address>:<port>/internal/management/jvm/threaddump
        // curl -L https://<address>:<port>/internal/management/jvm/heapdump -o heapdump.hprof
        final int port = managementConfig.port();
        if (port == 0) {
            logger.info("'management.port' is 0, using the same ports as 'ports'.");
            sb.route()
              .pathPrefix(managementConfig.path())
              .defaultServiceName("management")
              .build(ManagementService.of());
        } else {
            final SessionProtocol managementProtocol = managementConfig.protocol();
            final String address = managementConfig.address();
            if (address == null) {
                sb.port(new ServerPort(port, managementProtocol));
            } else {
                sb.port(new ServerPort(new InetSocketAddress(address, port), managementProtocol));
            }
            sb.virtualHost(port)
              .route()
              .pathPrefix(managementConfig.path())
              .defaultServiceName("management")
              .build(ManagementService.of());
        }
    }

    private static Function<? super HttpService, ? extends HttpService> contentEncodingDecorator() {
        return contentEncodingDecorator(StreamEncoderFactory.all());
    }

    private static Function<? super HttpService, ? extends HttpService> contentEncodingDecorator(
            List<StreamEncoderFactory> encoderFactories) {
        if (encoderFactories.isEmpty()) {
            return Function.identity();
        }
        return delegate -> EncodingService
                .builder()
                .encoderFactories(encoderFactories)
                .encodableContentTypes(contentType -> {
                    if ("application".equals(contentType.type())) {
                        final String subtype = contentType.subtype();
                        switch (subtype) {
                            case "json":
                            case "xml":
                            case "x-git-upload-pack-advertisement":
                            case "x-git-upload-pack-result":
                                return true;
                            default:
                                return subtype.endsWith("+json") ||
                                       subtype.endsWith("+xml");
                        }
                    }
                    return false;
                })
                .build(delegate);
    }

    private void configureMetrics(ServerBuilder sb, MeterRegistry registry) {
        sb.meterRegistry(registry);

        // expose the prometheus endpoint if the registry is either a PrometheusMeterRegistry or
        // CompositeMeterRegistry
        if (registry instanceof PrometheusMeterRegistry) {
            final PrometheusMeterRegistry prometheusMeterRegistry = (PrometheusMeterRegistry) registry;
            sb.service(METRICS_PATH,
                       PrometheusExpositionService.of(prometheusMeterRegistry.getPrometheusRegistry()));
        } else if (registry instanceof CompositeMeterRegistry) {
            final PrometheusMeterRegistry prometheusMeterRegistry = PrometheusMeterRegistries.newRegistry();
            ((CompositeMeterRegistry) registry).add(prometheusMeterRegistry);
            sb.service(METRICS_PATH,
                       PrometheusExpositionService.of(prometheusMeterRegistry.getPrometheusRegistry()));
            meterRegistryToBeClosed = prometheusMeterRegistry;
        } else {
            logger.info("Not exposing a prometheus endpoint for the type: {}", registry.getClass());
        }

        sb.decorator(MetricCollectingService.newDecorator(MeterIdPrefixFunction.ofDefault("api")));

        // Bind system metrics.
        new FileDescriptorMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new ClassLoaderMetrics().bindTo(registry);
        new UptimeMetrics().bindTo(registry);
        new DiskSpaceMetrics(cfg.dataDir()).bindTo(registry);
        new JvmGcMetrics().bindTo(registry);
        new JvmMemoryMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new JvmThreadDeadlockMetrics().bindTo(registry);

        // Bind global thread pool metrics.
        ExecutorServiceMetrics.monitor(registry, ForkJoinPool.commonPool(), "commonPool");
    }

    private void doStop() {
        if (server == null) {
            return;
        }

        final Server server = this.server;
        final CommandExecutor executor = this.executor;
        final ProjectManager pm = this.pm;
        final EncryptionStorageManager encryptionStorageManager = this.encryptionStorageManager;
        final ExecutorService repositoryWorker = this.repositoryWorker;
        final ExecutorService purgeWorker = this.purgeWorker;
        final SessionManager sessionManager = this.sessionManager;
        final MirrorRunner mirrorRunner = this.mirrorRunner;

        this.server = null;
        this.executor = null;
        this.encryptionStorageManager = null;
        this.pm = null;
        this.repositoryWorker = null;
        this.sessionManager = null;
        this.mirrorRunner = null;
        if (meterRegistryToBeClosed != null) {
            assert meterRegistry instanceof CompositeMeterRegistry;
            ((CompositeMeterRegistry) meterRegistry).remove(meterRegistryToBeClosed);
            meterRegistryToBeClosed.close();
            meterRegistryToBeClosed = null;
        }

        logger.info("Stopping the Central Dogma ..");
        if (!doStop(server, executor, pm, repositoryWorker, purgeWorker, sessionManager, mirrorRunner,
                    encryptionStorageManager)) {
            logger.warn("Stopped the Central Dogma with failure.");
        } else {
            logger.info("Stopped the Central Dogma successfully.");
        }
    }

    private static boolean doStop(
            @Nullable Server server, @Nullable CommandExecutor executor,
            @Nullable ProjectManager pm,
            @Nullable ExecutorService repositoryWorker, @Nullable ExecutorService purgeWorker,
            @Nullable SessionManager sessionManager, @Nullable MirrorRunner mirrorRunner,
            @Nullable EncryptionStorageManager encryptionStorageManager) {

        boolean success = true;

        // Stop the server first to reject new requests before stopping other resources.
        try {
            if (server != null) {
                logger.info("Stopping the RPC server ..");
                server.stop().join();
                logger.info("Stopped the RPC server.");
            }
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the RPC server:", t);
        }

        try {
            if (sessionManager != null) {
                logger.info("Stopping the session manager ..");
                sessionManager.close();
                logger.info("Stopped the session manager.");
            }
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the session manager:", t);
        }

        try {
            if (executor != null) {
                logger.info("Stopping the command executor ..");
                executor.stop().get(60, TimeUnit.SECONDS);
                logger.info("Stopped the command executor.");
            }
        } catch (TimeoutException unused) {
            success = false;
            logger.warn("Failed to stop the command executor in 60 seconds.");
        } catch (InterruptedException unused) {
            success = false;
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while stopping the command executor.");
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the command executor:", t);
        }

        try {
            if (pm != null) {
                logger.info("Stopping the project manager ..");
                pm.close(ShuttingDownException::new);
                logger.info("Stopped the project manager.");
            }
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the project manager:", t);
        }

        try {
            if (encryptionStorageManager != null) {
                logger.info("Stopping the encryption storage manager ..");
                encryptionStorageManager.close();
                logger.info("Stopped the encryption storage manager.");
            }
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the encryption storage manager:", t);
        }

        final BiFunction<ExecutorService, String, Boolean> stopWorker = (worker, name) -> {
            try {
                if (worker != null && !worker.isTerminated()) {
                    logger.info("Stopping the {} worker ..", name);
                    boolean interruptLater = false;
                    while (!worker.isTerminated()) {
                        worker.shutdownNow();
                        try {
                            worker.awaitTermination(1, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            // Interrupt later.
                            interruptLater = true;
                        }
                    }
                    logger.info("Stopped the {} worker.", name);

                    if (interruptLater) {
                        Thread.currentThread().interrupt();
                    }
                }
                return true;
            } catch (Throwable t) {
                logger.warn("Failed to stop the " + name + " worker:", t);
                return false;
            }
        };
        if (!stopWorker.apply(repositoryWorker, "repository")) {
            success = false;
        }
        if (!stopWorker.apply(purgeWorker, "purge")) {
            success = false;
        }

        try {
            if (mirrorRunner != null) {
                logger.info("Stopping the mirror runner..");
                mirrorRunner.close();
                logger.info("Stopped the mirror runner.");
            }
        } catch (Throwable t) {
            success = false;
            logger.warn("Failed to stop the mirror runner:", t);
        }

        return success;
    }

    private final class CentralDogmaStartStop extends StartStopSupport<Void, Void, Void, Void> {

        @Nullable
        private final PluginGroup pluginsForAllReplicas;

        CentralDogmaStartStop(@Nullable PluginGroup pluginsForAllReplicas) {
            super(GlobalEventExecutor.INSTANCE);
            this.pluginsForAllReplicas = pluginsForAllReplicas;
        }

        @Override
        protected CompletionStage<Void> doStart(@Nullable Void unused) throws Exception {
            return execute("startup", () -> {
                try {
                    final boolean success = CentralDogma.this.doStart();
                    if (success) {
                        if (pluginsForAllReplicas != null) {
                            final ProjectManager pm = CentralDogma.this.pm;
                            final CommandExecutor executor = CentralDogma.this.executor;
                            final MeterRegistry meterRegistry = CentralDogma.this.meterRegistry;
                            if (pm != null && executor != null && meterRegistry != null) {
                                pluginsForAllReplicas.start(cfg, pm, executor, meterRegistry, purgeWorker,
                                                            projectInitializer, mirrorAccessController).join();
                            }
                        }
                        serverHealth.setHealthy(true);
                    }
                } catch (Exception e) {
                    Exceptions.throwUnsafely(e);
                }
            });
        }

        @Override
        protected CompletionStage<Void> doStop(@Nullable Void unused) throws Exception {
            return execute("shutdown", () -> {
                if (pluginsForAllReplicas != null) {
                    final ProjectManager pm = CentralDogma.this.pm;
                    final CommandExecutor executor = CentralDogma.this.executor;
                    final MeterRegistry meterRegistry = CentralDogma.this.meterRegistry;
                    if (pm != null && executor != null && meterRegistry != null) {
                        pluginsForAllReplicas.stop(cfg, pm, executor, meterRegistry, purgeWorker,
                                                   projectInitializer, mirrorAccessController).join();
                    }
                }
                CentralDogma.this.doStop();
            });
        }

        private CompletionStage<Void> execute(String mode, Runnable task) {
            final CompletableFuture<Void> future = new CompletableFuture<>();
            final Thread thread = new Thread(() -> {
                try {
                    task.run();
                    future.complete(null);
                } catch (Throwable cause) {
                    future.completeExceptionally(cause);
                }
            }, "dogma-" + mode + "-0x" + Long.toHexString(CentralDogma.this.hashCode() & 0xFFFFFFFFL));
            thread.start();
            return future;
        }
    }
}
