package gg.grounds.permissions.velocity

import com.google.inject.Inject
import com.velocitypowered.api.command.CommandMeta
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.permission.PermissionsSetupEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.Dependency
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask
import gg.grounds.BuildInfo
import gg.grounds.i18n.Translations
import gg.grounds.permissions.InMemoryPermissionSnapshots
import gg.grounds.permissions.PermissionCheckScope
import gg.grounds.permissions.PermissionRefreshSession
import gg.grounds.permissions.PermissionSnapshotRefreshSweep
import gg.grounds.permissions.Permissions
import gg.grounds.permissions.SnapshotPermissions
import gg.grounds.permissions.catalog.PermissionManifest
import gg.grounds.permissions.catalog.PermissionManifestCollector
import gg.grounds.permissions.client.HttpPermissionRuntimeClient
import gg.grounds.permissions.client.ManifestRegistrationScheduler
import gg.grounds.permissions.client.PermissionRuntimeClient
import gg.grounds.permissions.client.PermissionRuntimeStatus
import gg.grounds.permissions.client.PermissionServiceConfig
import gg.grounds.permissions.client.PermissionSnapshotContext
import gg.grounds.permissions.client.SnapshotUnavailableException
import gg.grounds.permissions.invalidation.PermissionSnapshotInvalidationConfig
import gg.grounds.permissions.invalidation.PermissionSnapshotInvalidationLifecycle
import gg.grounds.presentation.VelocitySystemMessages
import gg.grounds.proxy.api.PlayerRoleQuery
import gg.grounds.proxy.api.ProxyServiceRegistry
import java.util.concurrent.TimeUnit
import org.slf4j.Logger

internal fun interface VelocityPermissionRuntimeClientFactory {
    fun create(
        config: PermissionServiceConfig,
        status: PermissionRuntimeStatus,
    ): PermissionRuntimeClient
}

internal fun interface VelocityPermissionSnapshotInvalidationStarter {
    fun start(
        config: PermissionSnapshotInvalidationConfig?,
        snapshots: InMemoryPermissionSnapshots,
        runtimeClient: PermissionRuntimeClient,
        context: PermissionSnapshotContext,
        proxy: ProxyServer,
        logger: Logger,
    ): AutoCloseable?
}

@Plugin(
    id = "plugin-permissions",
    name = "Grounds Permissions Plugin",
    version = BuildInfo.VERSION,
    description = "Loads and caches Minecraft network permission snapshots",
    authors = ["Grounds Development Team and contributors"],
    url = "https://github.com/groundsgg/plugin-permissions",
    // Optional, and the word is load order rather than need: permissions works perfectly well on a
    // proxy without plugin-proxy, it just has nowhere to publish the player's rank. Declaring it
    // makes Velocity start plugin-proxy first, so the registry exists by the time this plugin
    // writes into it, instead of leaving that to whichever order the directory happened to list.
    dependencies = [Dependency(id = "plugin-proxy", optional = true)],
)
class GroundsPermissionsPlugin
internal constructor(
    private val proxy: ProxyServer,
    private val logger: Logger,
    private val environmentProvider: () -> Map<String, String>,
    private val runtimeClientFactory: VelocityPermissionRuntimeClientFactory,
    private val snapshotInvalidationStarter: VelocityPermissionSnapshotInvalidationStarter,
) {
    @Inject
    constructor(
        proxy: ProxyServer,
        logger: Logger,
    ) : this(
        proxy,
        logger,
        System::getenv,
        DEFAULT_RUNTIME_CLIENT_FACTORY,
        DEFAULT_SNAPSHOT_INVALIDATION_STARTER,
    )

    private var manifestScheduler: ManifestRegistrationScheduler? = null
    private var commandMeta: CommandMeta? = null
    private var refreshSweep: PermissionSnapshotRefreshSweep? = null
    private var refreshTask: ScheduledTask? = null
    private var roleLookupExecutor: java.util.concurrent.ExecutorService? = null
    private var permissions: Permissions? = null
    private val snapshotInvalidationLifecycle =
        PermissionSnapshotInvalidationLifecycle(runtime = "velocity", logger = logger)

    init {
        logger.info(
            "Permissions plugin initialized successfully (plugin=plugin-permissions, version={})",
            BuildInfo.VERSION,
        )
    }

    @Subscribe
    fun onInitialize(@Suppress("UNUSED_PARAMETER") event: ProxyInitializeEvent) {
        snapshotInvalidationLifecycle.replace { initializeRuntime() }
    }

    private fun initializeRuntime(): AutoCloseable? {
        val config =
            VelocityPermissionsConfig.fromEnvironment(environmentProvider())
                ?: run {
                    logger.info(
                        "Permissions plugin disabled (plugin=plugin-permissions, reason=not_configured)"
                    )
                    return null
                }
        val runtimeStatus = PermissionRuntimeStatus()
        val runtimeClient = runtimeClientFactory.create(config.service, runtimeStatus)
        val messages =
            Translations.forBundleWithSystemRenderer(
                "gg.grounds.permissions.messages",
                javaClass.classLoader,
                systemRenderer = VelocitySystemMessages.renderer,
            )
        val manifestScheduler =
            ManifestRegistrationScheduler(client = runtimeClient, status = runtimeStatus)
        this.manifestScheduler = manifestScheduler

        val snapshots = InMemoryPermissionSnapshots()
        val listener =
            PermissionLoginListener(
                logger = logger,
                snapshots = snapshots,
                client = runtimeClient,
                context = config.context,
                messages = messages,
            )
        proxy.eventManager.register(this, listener)

        val refreshSweep =
            PermissionSnapshotRefreshSweep(
                snapshots = snapshots,
                onlineSessions = {
                    proxy.allPlayers.map { player ->
                        PermissionRefreshSession(
                            player.uniqueId,
                            { proxy.getPlayer(player.uniqueId).orElse(null) === player },
                        )
                    }
                },
                fetch = { playerId ->
                    try {
                        runtimeClient.fetchForRefresh(playerId, config.context)
                    } catch (exception: SnapshotUnavailableException) {
                        null
                    } catch (exception: RuntimeException) {
                        logger.error(
                            "Permission snapshot refresh failed (playerId={}, exceptionType={})",
                            playerId,
                            exception::class.java.name,
                        )
                        null
                    }
                },
            )
        this.refreshSweep?.close()
        this.refreshSweep = refreshSweep
        refreshTask?.cancel()
        refreshTask =
            proxy.scheduler
                .buildTask(
                    this,
                    Runnable {
                        try {
                            refreshSweep.run()
                        } catch (exception: RuntimeException) {
                            logger.error(
                                "Permission snapshot refresh sweep failed (serverType={}, serverId={}, exceptionType={})",
                                config.context.serverType ?: "none",
                                config.context.serverId ?: "none",
                                exception::class.java.name,
                            )
                        }
                    },
                )
                .repeat(config.refreshIntervalSeconds, TimeUnit.SECONDS)
                .schedule()

        val permissions =
            SnapshotPermissions(snapshots, defaultScope = config.context.toCheckScope())
        this.permissions = permissions

        // The rank, published for anyone who draws a name. service-permissions has always sent
        // prefix/color/sortOrder with the snapshot and this plugin has always cached them, but
        // nothing could read them without a permissions client of its own -- so a rank was
        // invisible in chat, in the tab list and in /online. Registering rather than exposing a
        // static keeps the dependency one-way: consumers ask the registry, not this plugin.
        publishRoleQuery(snapshots, config.service, config.context)
        loadCommandPermissions()?.let { commandPermissions ->
            val router =
                PermissionCommandRouter(
                    service =
                        PermissionCommandService(
                            snapshots = snapshots,
                            permissions = permissions,
                            refreshSnapshot = { playerId, _ -> listener.loadSnapshot(playerId) },
                            status =
                                PermissionCommandStatus(
                                    version = BuildInfo.VERSION,
                                    serviceUrl = config.service.serviceUri,
                                    context = config.context,
                                    runtimeStatus = runtimeStatus::snapshot,
                                ),
                        ),
                    findOnlinePlayer = { identifier ->
                        VelocityPermissionsCommand.findOnlinePlayer(proxy, identifier)
                    },
                    onlinePlayers = { VelocityPermissionsCommand.onlinePlayers(proxy) },
                    defaultScope =
                        PermissionCheckScopeArgument(
                            serverType = config.context.serverType,
                            server = config.context.serverId,
                        ),
                )
            val command =
                VelocityPermissionsCommand(
                    plugin = this,
                    proxy = proxy,
                    router = router,
                    commandPermissions = commandPermissions,
                    isAuthorized = { source, permission ->
                        VelocityPermissionsCommand.isPlayerAuthorized(
                            source,
                            permissions,
                            permission,
                        )
                    },
                    messages = messages,
                )
            val commandMeta =
                proxy.commandManager.metaBuilder("permissions").aliases("perm").plugin(this).build()
            proxy.commandManager.register(commandMeta, command)
            this.commandMeta = commandMeta

            logger.info(
                "Permissions commands registered successfully (root=permissions, alias=perm)"
            )
        }

        registerActivePermissionManifests(manifestScheduler, config)

        val snapshotInvalidations =
            snapshotInvalidationStarter.start(
                config = config.snapshotInvalidations,
                snapshots = snapshots,
                runtimeClient = runtimeClient,
                context = config.context,
                proxy = proxy,
                logger = logger,
            )

        logger.info(
            "Permissions plugin configured successfully (serviceUrl={}, serverType={}, serverId={})",
            config.service.serviceUri,
            config.context.serverType ?: "none",
            config.context.serverId ?: "none",
        )
        return snapshotInvalidations
    }

    @Subscribe
    fun onPermissionsSetup(event: PermissionsSetupEvent) {
        permissions?.let { event.provider = SnapshotPermissionProvider(it, event.provider) }
    }

    @Subscribe
    fun onShutdown(event: ProxyShutdownEvent) {
        refreshSweep?.close()
        refreshSweep = null
        snapshotInvalidationLifecycle.close()
        commandMeta?.let(proxy.commandManager::unregister)
        commandMeta = null
        roleLookupExecutor?.shutdownNow()
        roleLookupExecutor = null
        refreshTask?.cancel()
        refreshTask = null
        manifestScheduler?.close()
        manifestScheduler = null
        permissions = null
        // Leaving a query behind that answers out of a dead snapshot store would colour names
        // from whatever was cached when the plugin stopped.
        withProxyApi("unregister") { ProxyServiceRegistry.unregister(PlayerRoleQuery::class.java) }
    }

    /**
     * Publishes the rank query, if there is a proxy API to publish it into.
     *
     * `plugin-proxy-api` is compileOnly, so on a proxy without plugin-proxy the registry class
     * simply is not there. That must cost this plugin its rank publishing and nothing else --
     * permission checks are the job, and letting a NoClassDefFoundError out of here would take the
     * command registration below it down as well.
     */
    private fun publishRoleQuery(
        snapshots: InMemoryPermissionSnapshots,
        service: PermissionServiceConfig,
        context: PermissionSnapshotContext,
    ) {
        withProxyApi("register") {
            val executor =
                java.util.concurrent.ThreadPoolExecutor(
                    1,
                    2,
                    30,
                    TimeUnit.SECONDS,
                    java.util.concurrent.ArrayBlockingQueue(128),
                    java.util.concurrent.ThreadFactory { task ->
                        Thread(task, "grounds-tab-role-lookup").apply { isDaemon = true }
                    },
                )
            roleLookupExecutor = executor
            val displayClient = HttpPermissionRuntimeClient(config = service)
            val remote =
                RemotePlayerRoles(
                    fetchSnapshot = { displayClient.fetchDisplaySnapshot(it, context) },
                    executor = executor,
                    onFailure = { id ->
                        logger.debug("Remote display role unavailable (playerId={})", id)
                    },
                )
            ProxyServiceRegistry.register(
                PlayerRoleQuery::class.java,
                SnapshotRoleQuery(snapshots, remote::roleMetadataOf) {
                    proxy.getPlayer(it).isPresent
                },
            )
        }
    }

    private fun withProxyApi(action: String, block: () -> Unit) {
        try {
            block()
        } catch (error: NoClassDefFoundError) {
            logger.info(
                "Player rank not published ({}): plugin-proxy is not loaded (missing={})",
                action,
                error.message,
            )
        }
    }

    private fun loadCommandPermissions(): PermissionCommandPermissions? =
        try {
            PermissionCommandPermissions.fromManifest(
                PermissionManifest.loadRequiredResource(javaClass.classLoader)
            )
        } catch (exception: IllegalArgumentException) {
            logger.warn(
                "Permissions command registration skipped (originId=plugin-permissions, reason={})",
                exception.message ?: exception::class.java.simpleName,
            )
            null
        }

    private fun registerActivePermissionManifests(
        manifestScheduler: ManifestRegistrationScheduler,
        config: VelocityPermissionsConfig,
    ) {
        val collection =
            PermissionManifestCollector()
                .collect(discoverPermissionManifestOrigins(proxy.pluginManager.plugins))
        collection.failures.forEach { failure ->
            logger.warn(
                "Permission manifest skipped (originId={}, originVersion={}, reason={})",
                failure.origin.id,
                failure.origin.version,
                failure.reason,
            )
        }
        collection.manifests.forEach { collected ->
            manifestScheduler.register(
                manifest = collected.manifest,
                sourceVersion = collected.sourceVersion,
                context = config.context,
            )
        }
    }

    private companion object {
        val DEFAULT_RUNTIME_CLIENT_FACTORY =
            VelocityPermissionRuntimeClientFactory { config, status ->
                HttpPermissionRuntimeClient(config = config, status = status)
            }
        val DEFAULT_SNAPSHOT_INVALIDATION_STARTER =
            VelocityPermissionSnapshotInvalidationStarter {
                config,
                snapshots,
                runtimeClient,
                context,
                proxy,
                logger ->
                VelocityPermissionSnapshotInvalidations.start(
                    config = config,
                    snapshots = snapshots,
                    runtimeClient = runtimeClient,
                    context = context,
                    proxy = proxy,
                    logger = logger,
                )
            }
    }
}

data class VelocityPermissionsConfig(
    val service: PermissionServiceConfig,
    val context: PermissionSnapshotContext,
    val refreshIntervalSeconds: Long,
    val snapshotInvalidations: PermissionSnapshotInvalidationConfig? = null,
) {
    companion object {
        fun fromEnvironment(environment: Map<String, String>): VelocityPermissionsConfig? {
            val serviceUrl = environment["PERMISSIONS_SERVICE_URL"]?.takeIf { it.isNotBlank() }
            val tokenFile = environment["PERMISSIONS_TOKEN_FILE"]?.takeIf { it.isNotBlank() }
            if (serviceUrl == null && tokenFile == null) return null
            val requiredServiceUrl =
                serviceUrl ?: error("Missing required environment variable PERMISSIONS_SERVICE_URL")
            val requiredTokenFile =
                tokenFile ?: error("Missing required environment variable PERMISSIONS_TOKEN_FILE")
            return VelocityPermissionsConfig(
                service = PermissionServiceConfig.parse(requiredServiceUrl, requiredTokenFile),
                context =
                    PermissionSnapshotContext(
                        serverType =
                            environment["GROUNDS_PERMISSION_SERVER_TYPE"]?.takeIf {
                                it.isNotBlank()
                            },
                        serverId =
                            environment["GROUNDS_PERMISSION_SERVER_ID"]?.takeIf { it.isNotBlank() },
                        environment =
                            environment["GROUNDS_PERMISSION_ENVIRONMENT"]?.takeIf {
                                it.isNotBlank()
                            },
                    ),
                refreshIntervalSeconds =
                    environment["PERMISSIONS_REFRESH_INTERVAL_SECONDS"]
                        ?.takeIf { it.isNotBlank() }
                        ?.toLong() ?: DEFAULT_REFRESH_INTERVAL_SECONDS,
                snapshotInvalidations =
                    PermissionSnapshotInvalidationConfig.fromEnvironment(environment),
            )
        }

        private const val DEFAULT_REFRESH_INTERVAL_SECONDS = 60L
    }
}

fun PermissionSnapshotContext.toCheckScope(): PermissionCheckScope =
    PermissionCheckScope(serverType = serverType, server = serverId, environment = environment)
