package ai.starlake.quack

import java.util.Locale
import ai.starlake.quack.edge._
import ai.starlake.quack.edge.adapter._
import ai.starlake.quack.edge.auth.AuthenticationService
import ai.starlake.quack.edge.config.{
  AuthenticationConfig,
  AwsAuthConfig,
  AzureAuthConfig,
  DatabaseAuthConfig,
  GoogleAuthConfig,
  JwtAuthConfig,
  KeycloakAuthConfig,
  OpaConfig
}
import ai.starlake.quack.boot.{
  BootFactories,
  BootPreflight,
  CatalogReaders,
  EdgeRewriters,
  HaRuntimeWiring,
  ManagementAuthWiring,
  NettyMemory
}
import ai.starlake.quack.mail.{LogMailSender, MailSender, SmtpMailSender}
import ai.starlake.quack.model.{FederatedSourceType, RunningNode, TenantDb}
import ai.starlake.quack.observability.metrics.{
  MaintenanceMetrics,
  MetricsBindings,
  MetricsConfig,
  MetricsConfigCodec,
  MetricsEndpoint,
  MetricsRegistry,
  StatementInstruments
}
import ai.starlake.quack.ondemand._
import ai.starlake.quack.ondemand.api._
import ai.starlake.quack.ondemand.bootstrap.{DemoBootstrapHook, ServeProvisionHook}
import ai.starlake.quack.ondemand.telemetry.{
  AuditRecorder,
  EventJournal,
  FileAuditWriter,
  NoopTelemetryStore,
  PostgresTelemetryStore,
  StdoutTelemetrySink,
  TelemetryStore
}
import ai.starlake.quack.ondemand.ha.{
  HaCoordinator,
  HaPreconditions,
  LockSession,
  PgPoolLocker,
  PgStateChangePublisher,
  PoolLocker,
  StateChangePublisher
}
import ai.starlake.quack.ondemand.auth.GrantsLookup
import ai.starlake.quack.ondemand.catalog.DuckLakeCatalogReader
import ai.starlake.quack.ondemand.federation.{FederationBlobBuilder, SecretResolver}
import ai.starlake.quack.ondemand.state.FederatedSourceStore
import ai.starlake.quack.ondemand.runtime._
import ai.starlake.quack.ondemand.state.{
  BuiltinRbacBackfill,
  ControlPlaneStore,
  LiquibaseRunner,
  PatStore,
  PostgresControlPlaneStore,
  PostgresDbAdmin,
  ReleaseGate,
  UserStore
}
import cats.effect.{ExitCode, IO, IOApp}
import cats.effect.unsafe.implicits.global
import cats.syntax.foldable.*
import cats.syntax.traverse.*
import com.typesafe.scalalogging.LazyLogging
import pureconfig._
import pureconfig.generic.ProductHint
import pureconfig.generic.semiauto.deriveReader

object Main extends IOApp with LazyLogging:

  // First, before anything that can load a Netty class: Netty decides whether to count its direct
  // buffers apart from the JDK's when PlatformDependent initializes, and never again.
  NettyMemory.configure()

  // Match application.conf's camelCase keys instead of pureconfig's kebab-case
  // default; also shadows the `derives ConfigReader` defaults of the edge auth types.
  private val camelMapping: ConfigFieldMapping = ConfigFieldMapping(CamelCase, CamelCase)
  given ProductHint[K8sConfig]                 = ProductHint[K8sConfig](camelMapping)
  given ProductHint[AdminConfig]               = ProductHint[AdminConfig](camelMapping)
  given ProductHint[FederationConfig]          = ProductHint[FederationConfig](camelMapping)
  given ProductHint[ManagementOidcConfig]      = ProductHint[ManagementOidcConfig](camelMapping)
  given ProductHint[ManagementAuthConfig]      = ProductHint[ManagementAuthConfig](camelMapping)
  given ProductHint[LockoutConfig]             = ProductHint[LockoutConfig](camelMapping)
  given ProductHint[ManagerAuthConfig]         = ProductHint[ManagerAuthConfig](camelMapping)
  given ProductHint[DefaultMetastoreConfig]    = ProductHint[DefaultMetastoreConfig](camelMapping)
  given ProductHint[HaConfig]                  = ProductHint[HaConfig](camelMapping)
  given ProductHint[RestLimitsConfig]          = ProductHint[RestLimitsConfig](camelMapping)
  given ProductHint[NodeAuthzConfig]           = ProductHint[NodeAuthzConfig](camelMapping)
  given ProductHint[NodeExtensionsConfig]      = ProductHint[NodeExtensionsConfig](camelMapping)
  given ProductHint[NodeFilesConfig]           = ProductHint[NodeFilesConfig](camelMapping)
  given ProductHint[NodeAuthzLimitsConfig]     = ProductHint[NodeAuthzLimitsConfig](camelMapping)
  given ProductHint[TelemetryConfig]           = ProductHint[TelemetryConfig](camelMapping)
  given ProductHint[AuditFileConfig]           = ProductHint[AuditFileConfig](camelMapping)
  given ProductHint[MaintenanceConfig]         = ProductHint[MaintenanceConfig](camelMapping)
  given ProductHint[CatalogConfig]             = ProductHint[CatalogConfig](camelMapping)
  given ProductHint[RoutingConfig]             = ProductHint[RoutingConfig](camelMapping)
  given ProductHint[AutoscaleConfig]           = ProductHint[AutoscaleConfig](camelMapping)
  given ProductHint[SplitConfig]               = ProductHint[SplitConfig](camelMapping)
  given ProductHint[EngineConfig]              = ProductHint[EngineConfig](camelMapping)
  given ProductHint[TenantFilesConfig]         = ProductHint[TenantFilesConfig](camelMapping)
  given ProductHint[UserS3Config]              = ProductHint[UserS3Config](camelMapping)
  given ProductHint[BranchingConfig]           = ProductHint[BranchingConfig](camelMapping)
  given ProductHint[FleetConfig]               = ProductHint[FleetConfig](camelMapping)
  given ProductHint[ManagedObjectStoreConfig]  = ProductHint[ManagedObjectStoreConfig](camelMapping)
  given ProductHint[EmbeddedPostgresConfig]    = ProductHint[EmbeddedPostgresConfig](camelMapping)
  given ProductHint[SmtpConfig]                = ProductHint[SmtpConfig](camelMapping)
  given ProductHint[McpConfig]                 = ProductHint[McpConfig](camelMapping)
  given ProductHint[PatConfig]                 = ProductHint[PatConfig](camelMapping)
  given ProductHint[ManagerConfig]             = ProductHint[ManagerConfig](camelMapping)
  given ProductHint[FlightConfig]              = ProductHint[FlightConfig](camelMapping)
  given ProductHint[QuackNativeConfig]         = ProductHint[QuackNativeConfig](camelMapping)
  given ProductHint[RestEdgeConfig]            = ProductHint[RestEdgeConfig](camelMapping)
  given ProductHint[DatabaseAuthConfig]        = ProductHint[DatabaseAuthConfig](camelMapping)
  given ProductHint[KeycloakAuthConfig]        = ProductHint[KeycloakAuthConfig](camelMapping)
  given ProductHint[GoogleAuthConfig]          = ProductHint[GoogleAuthConfig](camelMapping)
  given ProductHint[AzureAuthConfig]           = ProductHint[AzureAuthConfig](camelMapping)
  given ProductHint[AwsAuthConfig]             = ProductHint[AwsAuthConfig](camelMapping)
  given ProductHint[JwtAuthConfig]             = ProductHint[JwtAuthConfig](camelMapping)
  given ProductHint[AuthenticationConfig]      = ProductHint[AuthenticationConfig](camelMapping)
  given ProductHint[HibernationConfig]         = ProductHint[HibernationConfig](camelMapping)

  given ConfigReader[K8sConfig]                = deriveReader[K8sConfig]
  given ConfigReader[AdminConfig]              = deriveReader[AdminConfig]
  given ConfigReader[FederationConfig]         = deriveReader[FederationConfig]
  given ConfigReader[ManagementOidcConfig]     = deriveReader[ManagementOidcConfig]
  given ConfigReader[ManagementAuthConfig]     = deriveReader[ManagementAuthConfig]
  given ConfigReader[LockoutConfig]            = deriveReader[LockoutConfig]
  given ConfigReader[ManagerAuthConfig]        = deriveReader[ManagerAuthConfig]
  given ConfigReader[DefaultMetastoreConfig]   = deriveReader[DefaultMetastoreConfig]
  given ConfigReader[HaConfig]                 = deriveReader[HaConfig]
  given ConfigReader[RestLimitsConfig]         = deriveReader[RestLimitsConfig]
  given ConfigReader[NodeAuthzConfig]          = deriveReader[NodeAuthzConfig]
  given ConfigReader[NodeExtensionsConfig]     = deriveReader[NodeExtensionsConfig]
  given ConfigReader[NodeFilesConfig]          = deriveReader[NodeFilesConfig]
  given ConfigReader[NodeAuthzLimitsConfig]    = deriveReader[NodeAuthzLimitsConfig]
  given ConfigReader[AuditFileConfig]          = deriveReader[AuditFileConfig]
  given ConfigReader[TelemetryConfig]          = deriveReader[TelemetryConfig]
  given ConfigReader[MaintenanceConfig]        = deriveReader[MaintenanceConfig]
  given ConfigReader[CatalogConfig]            = deriveReader[CatalogConfig]
  given ConfigReader[RoutingConfig]            = deriveReader[RoutingConfig]
  given ConfigReader[AutoscaleConfig]          = deriveReader[AutoscaleConfig]
  given ConfigReader[SplitConfig]              = deriveReader[SplitConfig]
  given ConfigReader[EngineConfig]             = deriveReader[EngineConfig]
  given ConfigReader[TenantFilesConfig]        = deriveReader[TenantFilesConfig]
  given ConfigReader[UserS3Config]             = deriveReader[UserS3Config]
  given ConfigReader[ManagedObjectStoreConfig] = deriveReader[ManagedObjectStoreConfig]
  given ConfigReader[EmbeddedPostgresConfig]   = deriveReader[EmbeddedPostgresConfig]
  given ConfigReader[SmtpConfig]               = deriveReader[SmtpConfig]
  given ConfigReader[McpConfig]                = deriveReader[McpConfig]
  given ConfigReader[PatConfig]                = deriveReader[PatConfig]
  given ConfigReader[ManagerConfig]            = deriveReader[ManagerConfig]
  given ConfigReader[FlightConfig]             = deriveReader[FlightConfig]
  given ConfigReader[QuackNativeConfig]        = deriveReader[QuackNativeConfig]
  given ConfigReader[RestEdgeConfig]           = deriveReader[RestEdgeConfig]
  given ConfigReader[DatabaseAuthConfig]       = deriveReader[DatabaseAuthConfig]
  given ConfigReader[KeycloakAuthConfig]       = deriveReader[KeycloakAuthConfig]
  given ConfigReader[GoogleAuthConfig]         = deriveReader[GoogleAuthConfig]
  given ConfigReader[AzureAuthConfig]          = deriveReader[AzureAuthConfig]
  given ConfigReader[AwsAuthConfig]            = deriveReader[AwsAuthConfig]
  given ConfigReader[JwtAuthConfig]            = deriveReader[JwtAuthConfig]
  given ConfigReader[AuthenticationConfig]     = deriveReader[AuthenticationConfig]
  import MetricsConfigCodec.given

  /** Runs the subcommand `args` names (`manifest export`, `manifest import`, `admin
    * reset-password`, `demo`), or boots the manager when they name none.
    */
  def run(args: List[String]): IO[ExitCode] =
    // Route JUL through slf4j: grpc-netty logs via JUL directly, and without the
    // bridge its benign stream-cancel warnings print raw to stderr, unfilterable.
    org.slf4j.bridge.SLF4JBridgeHandler.removeHandlersForRootLogger()
    org.slf4j.bridge.SLF4JBridgeHandler.install()
    args match
      case "manifest" :: "export" :: Nil =>
        IO.blocking {
          val mgrCfg = ConfigSource.default.at("quack-on-demand").loadOrThrow[ManagerConfig]
          val store  = PostgresControlPlaneStore.fromDefaultMetastore(
            mgrCfg.defaultMetastore.asMap,
            tls = PgTls.fromConfig(mgrCfg.defaultMetastore)
          )
          ai.starlake.quack.cli.ManifestCli.exportTo(store, System.out)
        }.map(rc => if rc == 0 then ExitCode.Success else ExitCode.Error)
      case "manifest" :: "import" :: Nil =>
        IO.blocking {
          val mgrCfg = ConfigSource.default.at("quack-on-demand").loadOrThrow[ManagerConfig]
          val store  = PostgresControlPlaneStore.fromDefaultMetastore(
            mgrCfg.defaultMetastore.asMap,
            tls = PgTls.fromConfig(mgrCfg.defaultMetastore)
          )
          ai.starlake.quack.cli.ManifestCli.importFrom(
            store,
            System.in,
            mgrCfg.requireEncryption,
            mgrCfg.tenantFiles.rootOpt
          )
        }.map(rc => if rc == 0 then ExitCode.Success else ExitCode.Error)
      case "admin" :: "reset-password" :: rest =>
        IO.blocking(
          ai.starlake.quack.cli.AdminResetCli.run(rest, System.in, System.out, System.err)
        ).map(ExitCode(_))
      case "demo" :: rest =>
        onSupportedHost()(ai.starlake.quack.ondemand.demo.DemoRunner.runDemo(rest))
      case _ =>
        onSupportedHost()(normalManagerRun)

  /** Starts the manager or the demo only on a host that can run it. An Intel Mac (or an x86_64 JVM
    * under Rosetta) is refused here, before the demo's or the embedded control plane's Postgres
    * starts: none is shipped for it, and zonky's "Missing embedded postgres binaries" would say
    * nothing of why. The message goes to stderr, with no stack trace.
    */
  private[quack] def onSupportedHost(
      refusal: => Option[String] = ai.starlake.quack.edge.adapter.QuackNativeSupport.hostRefusal()
  )(start: => IO[ExitCode]): IO[ExitCode] =
    IO.blocking(refusal).flatMap {
      case Some(msg) => IO.blocking(System.err.println(msg)).as(ExitCode.Error)
      case None      => start
    }

  /** Runs `boot` with the control plane's Postgres coordinates resolved.
    *
    * With `embeddedPostgres.enabled = false` (the default) this is the identity: `boot` receives
    * both configs verbatim and no server is started, so existing deployments are untouched.
    *
    * With it enabled, a persistent embedded Postgres is started first, the control-plane database
    * is ensured, and ONLY the five Postgres coordinates are projected onto `mgrCfg`. `authCfg`'s
    * `database` sub-block (`jdbcUrl`/`username`/`password`) is ALSO re-anchored to the same live
    * server: those fields are HOCON substitutions of `defaultMetastore.*` resolved at config-load
    * time, before this server exists, so left alone they would still point at the config-file
    * coordinates while `seedAdminUsers` writes the admin row into the embedded server -- the auth
    * split-brain this wrapper exists to close. See `EmbeddedControlPlane.applyAuthCoordinates` for
    * the per-key env-override rule. The server is stopped (never deleted) on every exit path via
    * `guarantee`, including a failed boot (a refusal `bootManager` throws while it builds its IO
    * included: `boot` is deferred), including a failure in the control-plane database ensure step.
    *
    * This is deliberately NOT `DemoConfig.overlay`: it does not touch `runtimeType`, TLS, or ACL,
    * so a persistent embedded install keeps the normal secure posture. `DemoConfig.overlay` remains
    * reachable only from `DemoRunner.runDemo`.
    */
  private[quack] def withEmbeddedControlPlane(
      mgrCfg: ManagerConfig,
      authCfg: AuthenticationConfig,
      env: String => Option[String] = sys.env.get
  )(boot: (ManagerConfig, AuthenticationConfig) => IO[ExitCode]): IO[ExitCode] =
    if !mgrCfg.embeddedPostgres.enabled then boot(mgrCfg, authCfg)
    else
      IO.blocking(ai.starlake.quack.boot.EmbeddedControlPlane.start(mgrCfg.embeddedPostgres))
        .flatMap { cp =>
          // Deferred: `bootManager` runs its refusals (sys.error) while it builds its IO, and an
          // eager call would throw before `guarantee` is attached, leaving the server running.
          (IO.blocking(cp.ensureDatabase(mgrCfg.defaultMetastore.dbName)) *>
            IO.defer(
              boot(
                ai.starlake.quack.boot.EmbeddedControlPlane.applyCoordinates(mgrCfg, cp),
                ai.starlake.quack.boot.EmbeddedControlPlane.applyAuthCoordinates(
                  authCfg,
                  cp,
                  mgrCfg.defaultMetastore.dbName,
                  env
                )
              )
            )).guarantee(IO.blocking(cp.stop()))
        }

  private def normalManagerRun: IO[ExitCode] =
    val source   = ConfigSource.default
    val mgrCfg   = source.at("quack-on-demand").loadOrThrow[ManagerConfig]
    val edgeCfg  = source.at("quack-flightsql").loadOrThrow[FlightConfig]
    val quackCfg = source.at("quack-native").loadOrThrow[QuackNativeConfig]
    val restCfg  = source.at("quack-data-edge").loadOrThrow[RestEdgeConfig]
    val authCfg  = source.at("quack-flightsql.auth").loadOrThrow[AuthenticationConfig]
    val opaCfg   = OpaConfig
      .validate(source.at("quack-flightsql.opa").loadOrThrow[OpaConfig])
      .fold(err => throw new IllegalArgumentException(err), identity)
    val metricsCfg = source.at("quack-on-demand.metrics").loadOrThrow[MetricsConfig]
    val discovered = ai.starlake.quack.ondemand.module.ModuleLoader.discover()
    ai.starlake.quack.ondemand.federation.FederatedSourceProviders
      .install(discovered.flatMap(_.federatedSourceProviders))
      .left
      .foreach(msg => throw new IllegalStateException(s"module source types refused: $msg"))
    ai.starlake.quack.edge.authz.FunctionClasses
      .installExtra(discovered.flatMap(_.functionClasses))
      .left
      .foreach(msg => throw new IllegalStateException(s"module function classes refused: $msg"))
    withEmbeddedControlPlane(mgrCfg, authCfg) { (resolved, resolvedAuth) =>
      bootManager(
        resolved,
        edgeCfg,
        resolvedAuth,
        metricsCfg,
        opaCfg,
        demoControlPlane = false,
        modules = discovered,
        quackCfg = Some(quackCfg),
        restCfg = Some(restCfg)
      )
    }

  private[quack] def bootManager(
      mgrCfg0: ManagerConfig,
      edgeCfg: FlightConfig,
      authCfg: AuthenticationConfig,
      metricsCfg: MetricsConfig,
      /** Validated `quack-flightsql.opa` block (`OpaConfig.validate`). No default: every caller
        * must load and validate it, so a bad QOD_ACL_MODE / QOD_OPA_URL fails boot everywhere.
        */
      opaCfg: OpaConfig,
      /** Whether the control plane is the demo's `DemoPostgres` (trust authentication on loopback),
        * which no configuration path says: true only from `DemoRunner`. The security audit judges
        * it as it judges `qod serve`'s embedded control plane. No default: a caller that starts a
        * trust-auth Postgres and forgets it would read `ok`.
        */
      demoControlPlane: Boolean,
      modules: List[ai.starlake.quack.spi.ManagerModule] = Nil,
      /** The native Quack front door block; loaded from `quack-native` when the caller does not
        * pass one (demo and serve overlays set their system properties before this runs).
        */
      quackCfg: Option[QuackNativeConfig] = None,
      /** The REST data edge block; loaded from `quack-data-edge` when the caller does not pass one.
        */
      restCfg: Option[RestEdgeConfig] = None,
      /** What the retired-setting gate reads (`BootPreflight.checkRetiredSettings`): the process
        * environment and the raw configuration. Tests pass their own.
        */
      env: String => Option[String] = sys.env.get,
      rawConfig: com.typesafe.config.Config = com.typesafe.config.ConfigFactory.load(),
      /** Whether this JDK has `HttpClient.shutdownNow` (21 and later); tests pass their own. */
      shutdownNowAvailable: Boolean = ai.starlake.quack.edge.BoundedHttp.canShutdownNow
  ): IO[ExitCode] =
    // The retired settings first, at the top of bootManager, before it opens any socket: they read
    // the configuration alone. One asking for what the manager cannot do (QOD_ACL_ENABLED or
    // QOD_NODE_LOCKDOWN set to off, QOD_ACL_FILTERED_METADATA, QOD_ACL_DIALECT) refuses boot before
    // HA validation; the ignored ones (QOD_API_KEY, QOD_ADMIN_ROLE, the switches set to on) are
    // warned on stderr, which the default ERROR log level cannot swallow.
    BootPreflight.checkRetiredSettings(env, rawConfig) match
      case Left(refusal)   => sys.error(refusal)
      case Right(warnings) => warnings.foreach(w => System.err.println(w))
    val pgTls = PgTls.fromConfig(mgrCfg0.defaultMetastore)
    BootPreflight.checkPgTls(pgTls).left.foreach(sys.error)
    val resolvedAuthCfg = authCfg.copy(database =
      authCfg.database.copy(
        jdbcUrl =
          PgJdbcUrl.resolveAuthUrl(authCfg.database.jdbcUrl, mgrCfg0.defaultMetastore, pgTls)
      )
    )
    // A JDK below 21 cannot shut an HTTP client down, which the manager relies on to close what a
    // refused answer leaves open: said on stderr, since the launcher does not refuse such a JDK.
    BootPreflight.checkHttpClientShutdown(shutdownNowAvailable).foreach(w => System.err.println(w))
    // Netty counting its direct buffers in the JDK's budget lets a flood of FlightSQL calls starve a
    // socket read on another listener, which halts the manager: said on stderr as well.
    NettyMemory.warning().foreach(w => System.err.println(w))
    // Tenant folders with nodes that cannot read them.
    BootPreflight.checkNodeFiles(mgrCfg0.nodeFiles, mgrCfg0.tenantFiles).left.foreach(sys.error)
    // A Kubernetes node port with no exchange port above it: every pod would be refused.
    BootPreflight
      .checkKubernetesNodePort(mgrCfg0.runtimeType, mgrCfg0.k8s.quackPort)
      .left
      .foreach(sys.error)
    // The seeded accounts are tenant-less: only kind admin makes them superusers.
    BootPreflight.checkAdminKind(mgrCfg0.admin.kind).left.foreach(sys.error)
    // The Azure credential chain the nodes receive, and a default data path it cannot sign.
    BootPreflight
      .checkAzureStore(env, mgrCfg0.defaultMetastore.dataPath)
      .left
      .foreach(sys.error)
    // Then an empty FlightSQL auth chain: the edge and the Quack front door would refuse every
    // client.
    BootPreflight.checkEdgeAuthAvailable(authCfg).left.foreach(msg => sys.error(msg))
    // Then a manager nothing could create a session on (a personal access token is minted with
    // one): `/api` would be unreachable.
    BootPreflight
      .checkLoginAvailable(
        AuthenticationService.configuresPasswordProvider(authCfg),
        mgrCfg0.auth.management
      )
      .left
      .foreach(msg => sys.error(msg))
    val quackCfgResolved: QuackNativeConfig =
      quackCfg.getOrElse(ConfigSource.default.at("quack-native").loadOrThrow[QuackNativeConfig])
    val restCfgResolved: RestEdgeConfig =
      restCfg.getOrElse(ConfigSource.default.at("quack-data-edge").loadOrThrow[RestEdgeConfig])
    HaPreconditions
      .validate(
        mgrCfg0.ha.enabled,
        mgrCfg0.runtimeType,
        mgrCfg0.ha.leaderRetrySec,
        mgrCfg0.embeddedPostgres.enabled
      )
      .left
      .foreach(msg => sys.error(msg))

    mgrCfg0.fleet
      .validateForRuntime(mgrCfg0.runtimeType)
      .left
      .foreach(msg => sys.error(msg))

    TelemetryConfig
      .validate(
        mgrCfg0.telemetry.store,
        mgrCfg0.telemetry.stmtHistoryRetentionDays,
        mgrCfg0.telemetry.auditSink,
        mgrCfg0.telemetry.auditFile
      )
      .left
      .foreach(msg => sys.error(msg))

    // The native Quack client (libquackwire) is the manager's only client to its nodes: load it
    // now, so a platform without a working build refuses to boot with the reason instead of
    // failing every statement later.
    ai.starlake.quack.edge.adapter.QuackNativeSupport
      .bootCheck()
      .left
      .foreach(msg => sys.error(msg))

    // Nodes started on this host run qod-node: resolve it now, after the native check loaded
    // libduckdb (a bundled qod-node links the same one), so a manager that could not start a single
    // node refuses to boot with the reason.
    val qodNodeBin: Option[java.nio.file.Path] =
      if BootFactories.runsLocalNodes(mgrCfg0) then
        ai.starlake.quack.ondemand.runtime.QodNodeBinary.default match
          case Left(msg)  => sys.error(msg)
          case Right(bin) => Some(bin)
      else None
    RestEdgeConfig
      .validate(restCfgResolved, edgeCfg.resumeHoldTimeoutSec)
      .left
      .foreach(msg => sys.error(msg))
    // On stderr, not the logger, whose default level is ERROR: behind a proxy the edge trusts, an
    // empty QOD_DATA_EDGE_TRUSTED_PROXIES puts every client under one throttle key.
    restCfgResolved.noTrustedProxiesWarning.foreach(w => System.err.println(w))

    // Lockout enabled with no SMTP relay would strand a locked-out user with no way
    // back in. Pure check, no DB/network required, so it runs before the Postgres
    // preflight below.
    BootPreflight
      .checkLockoutSmtp(mgrCfg0.auth.lockout.enabled, mgrCfg0.smtp.host)
      .left
      .foreach(msg => sys.error(msg))
    logger.info(
      if mgrCfg0.auth.lockout.enabled then
        s"account lockout: enabled (locks after ${mgrCfg0.auth.lockout.maxFailures} consecutive failed logins)"
      else "account lockout: disabled"
    )

    // The listener nodes call back for verdicts needs a port of its own, and the URL they call must
    // be reachable from the runtime's nodes: on Kubernetes this pod's address (the chart sets
    // QOD_POD_IP), in fleet mode the address the servers heartbeat to. Configuration only, so it
    // runs before the Postgres preflight. The line is printed, not logged, as the session secret's
    // source is: the logger's default ERROR root level would swallow it, and operators need to see
    // which URL their nodes call.
    val internalPort =
      BootPreflight.checkInternalPort(
        mgrCfg0.nodeAuthz,
        mgrCfg0.port,
        edgeCfg.port,
        Option.when(quackCfgResolved.enabled)(quackCfgResolved.port),
        mgrCfg0.minPort,
        mgrCfg0.maxPort
      ) match
        case Left(msg)   => sys.error(msg)
        case Right(port) => port
    val internalHost =
      BootPreflight.internalBindHost(mgrCfg0.nodeAuthz, mgrCfg0.host, mgrCfg0.port)
    BootPreflight.checkInternalUrl(
      mgrCfg0.runtimeType,
      mgrCfg0.nodeAuthz,
      mgrCfg0.port
    ) match
      case Left(msg)  => sys.error(msg)
      case Right(url) => println(BootPreflight.decideUrlLine(url, internalHost, internalPort))

    // Refuse to start when the control-plane Postgres is unreachable, with a clear
    // message instead of a raw JDBC stack trace from the Liquibase apply below.
    Banner.postgresPreflight(mgrCfg0.defaultMetastore.asMap, tls = pgTls) match
      case Left(message) =>
        println(message)
        sys.exit(1)
      case Right(()) => ()

    // The release gate (#221, #222): refuse a jump past this release's min_from_version, and a
    // schema a newer release changed one way, before Liquibase touches anything; record this
    // release once the schema is applied.
    val releaseGate = ReleaseGate.fromDefaultMetastore(mgrCfg0.defaultMetastore.asMap, tls = pgTls)
    releaseGate.check() match
      case Left(message) =>
        println(message)
        sys.exit(1)
      case Right(notes) => notes.foreach(System.err.println)
    LiquibaseRunner.fromDefaultMetastore(mgrCfg0.defaultMetastore.asMap, tls = pgTls).run()
    releaseGate.record()

    // The session JWT secret: QOD_SESSION_JWT_SECRET when set, else the control plane's, created by
    // the first boot (so it needs the schema applied just above). The rest of the boot runs in
    // bootResolved, where only the resolved configuration is in scope: every component that signs
    // or verifies with it (sessions, password-reset links, the OIDC state and SQL-token signers)
    // reads it from there.
    val mgrCfg: ManagerConfig = BootPreflight.withSessionSecret(
      mgrCfg0, {
        val dm = mgrCfg0.defaultMetastore
        val ds = new org.postgresql.ds.PGSimpleDataSource()
        ds.setURL(PgJdbcUrl.build(dm.pgHost, dm.pgPort, dm.dbName, tls = pgTls))
        ds.setUser(dm.pgUser)
        ds.setPassword(dm.pgPassword)
        ds
      }
    )
    bootResolved(
      mgrCfg,
      edgeCfg,
      resolvedAuthCfg,
      metricsCfg,
      opaCfg,
      modules,
      quackCfgResolved,
      restCfgResolved,
      qodNodeBin,
      internalHost,
      internalPort,
      demoControlPlane
    )

  /** The boot after the Liquibase apply and the session secret's resolution: `mgrCfg` carries the
    * resolved secret, and the configuration as loaded is not in scope. `internalHost` and
    * `internalPort` are where the node verdict listener binds (checked at the top of the boot).
    */
  private def bootResolved(
      mgrCfg: ManagerConfig,
      edgeCfg: FlightConfig,
      authCfg: AuthenticationConfig,
      metricsCfg: MetricsConfig,
      opaCfg: OpaConfig,
      modules: List[ai.starlake.quack.spi.ManagerModule],
      quackCfgResolved: QuackNativeConfig,
      restCfgResolved: RestEdgeConfig,
      qodNodeBin: Option[java.nio.file.Path],
      internalHost: String,
      internalPort: Int,
      demoControlPlane: Boolean
  ): IO[ExitCode] =

    val pgTls = PgTls.fromConfig(mgrCfg.defaultMetastore)
    ai.starlake.quack.ondemand.module.ModuleMigrations.run(
      modules,
      mgrCfg.defaultMetastore.asMap,
      runnerFor =
        (meta, path) => () => LiquibaseRunner.fromDefaultMetastore(meta, path, tls = pgTls).run()
    )

    // Probe the database-auth query shape now instead of at first login. Must run AFTER the
    // Liquibase apply above.
    if authCfg.database.enabled then BootPreflight.probeAuthDatabase(authCfg.database)

    // Lockout enforces against qodstate_user in the CONTROL-PLANE database (the defaultMetastore
    // URL UserStore uses below), NOT the auth database. If an operator points QOD_AUTH_DB_JDBC_URL
    // at a different database, lockout writes hit 0 rows and isLocked is always false -- the control
    // fails open while boot claims it is enabled. Refuse that combination, then probe the
    // control-plane db (where the columns actually live) for failed_attempts/locked_at/email.
    if mgrCfg.auth.lockout.enabled then
      val dm              = mgrCfg.defaultMetastore
      val controlPlaneUrl = PgJdbcUrl.build(dm.pgHost, dm.pgPort, dm.dbName, tls = pgTls)
      if authCfg.database.enabled then
        BootPreflight
          .checkLockoutDbCoherence(
            lockoutEnabled = true,
            controlPlaneUrl = controlPlaneUrl,
            authUrl = authCfg.database.jdbcUrl
          )
          .left
          .foreach(msg => sys.error(msg))
      BootPreflight.probeLockoutColumns(controlPlaneUrl, dm.pgUser, dm.pgPassword)

    // One shared Hikari pool against qodstate_user; closed in the shutdown hook.
    val userStore =
      UserStore.fromDefaultMetastore(
        mgrCfg.defaultMetastore.asMap,
        mgrCfg.auth.lockout,
        tls = pgTls
      )
    BootPreflight.seedAdminUsers(userStore, mgrCfg.admin)

    // Personal access tokens live next to the user rows they reference (qodstate_pat
    // FKs qodstate_user); its own small Hikari pool, closed in the shutdown hook.
    val patStore = PatStore.fromDefaultMetastore(mgrCfg.defaultMetastore.asMap, tls = pgTls)
    // Resolves a PAT bearer to its owner's principal for /api admission. Grants are
    // row-only BY CONTRACT (PatAuthenticator's scaladoc): a PAT is bound to one
    // qodstate_user row, and an identity-keyed lookup would fold in the grants of a
    // same-named user in another tenant.
    // The supervisor is built further down; nothing resolves a token before the REST server binds,
    // which is after it is set.
    val supervisorRef =
      new java.util.concurrent.atomic.AtomicReference[Option[PoolSupervisor]](None)
    val patAuthenticator = new ai.starlake.quack.ondemand.auth.PatAuthenticator(
      patStore,
      userById = userStore.userById,
      grantsFor = u => List(ai.starlake.quack.ondemand.state.UserGrant(u.tenant, u.kind)),
      tenantDisabled = id => supervisorRef.get().exists(_.tenantDisabled(id)),
      // Same reference (issue #274): until the supervisor is set it answers None, so a staff
      // token holds no platform permission. Never open: nothing grants by default.
      staffPrincipal = n => supervisorRef.get().flatMap(_.staffPrincipal(n))
    )

    val secretResolver: SecretResolver =
      BootFactories.secretResolver(mgrCfg.federation.secretStore)
    logger.info(
      s"federation: secretStore=${mgrCfg.federation.secretStore}, resolver=${secretResolver.getClass.getSimpleName}"
    )

    // Task 4 wires this into the reset-link handler; log-only until QOD_SMTP_HOST is set.
    val mailSender: MailSender = mgrCfg.smtp.host.filter(_.nonEmpty) match
      case Some(_) => new SmtpMailSender(mgrCfg.smtp)
      case None    => new LogMailSender()

    // Out of routing until this replica's health probe has checked a node as the process it runs
    // as: the probe below checks a node it has not seen within a fraction of a second.
    val tracker =
      new NodeLoadTracker(unchecked = NodeLoadTracker.Unchecked.OutOfRouting)
    val engineStatsTracker = new EngineStatsTracker
    // Each node's authorization counters (decision 26): the health probe reads them on healthy
    // ticks on every replica, MetricsBindings exports them as qod_node_authz_<counter>_total from
    // the HA leader only.
    val nodeAuthzStats = new NodeAuthzStatsTracker
    logger.info("state storage: postgres (normalized qodstate_* tables via Liquibase)")
    val store: PostgresControlPlaneStore =
      PostgresControlPlaneStore.fromDefaultMetastore(
        mgrCfg.defaultMetastore.asMap,
        tls = PgTls.fromConfig(mgrCfg.defaultMetastore)
      )
    // After every module changelog (above) and before pool restore, which renders federated
    // sources: modules whose providers need stored state load it here (ManagerModule.prepare).
    ai.starlake.quack.ondemand.module.ModuleMigrations
      .prepare(modules, store.jdbcDataSource, com.typesafe.config.ConfigFactory.load())
    // Each tenant's policy version (Liquibase 0050): NodeKeys stamps it into every handle, the
    // supervisor refreshes it after RBAC mutations and restores. One instance for both.
    val policyVersions =
      new ai.starlake.quack.edge.authz.PolicyVersionCache(() => store.policyVersions())
    // Each user's own S3 credentials (Liquibase 0052): NodeKeys digests them into every handle,
    // the supervisor refreshes them with the policy versions, the internal credentials endpoint
    // serves them to nodes. One instance for the three.
    val userS3 =
      new ai.starlake.quack.edge.authz.UserS3CredentialCache(() => store.listAllUserS3Credentials())
    // What NodeKeys digests and the credentials endpoint serves: the cache without a credential
    // whose scope now lies at or under a database data folder that counts against its user, nor
    // one whose endpoint
    // QOD_USER_S3_ALLOWED_ENDPOINTS no longer lists (checked at add, and here again since a
    // restart may have shortened the list). The deny set is the location rules', built after the
    // supervisor (denySet is set there); until then nothing is served.
    val denySet = new java.util.concurrent.atomic.AtomicReference[
      String => Either[String, List[String]]
    ](_ => Left("the database data folders are not loaded yet"))
    val servedUserS3 =
      new ai.starlake.quack.edge.authz.ServedUserS3Credentials(
        userS3,
        userId => denySet.get()(userId),
        mgrCfg.userS3.endpoints
      )
    // The nonces of the handles this replica mints: the credentials endpoint answers only those.
    // Both bounded by QOD_AUTHZ_HANDLE_CONTEXTS_MAX, kept 360 s each.
    val issuedHandles =
      new ai.starlake.quack.edge.authz.IssuedHandles(mgrCfg.nodeAuthz.handleContextsMax.toLong)
    // The authorization context of every handle this replica mints, by nonce: the decision
    // endpoint judges a node's statement with the context its handle was minted for.
    val mintedHandles =
      new ai.starlake.quack.edge.authz.MintedHandles(mgrCfg.nodeAuthz.handleContextsMax.toLong)
    // What the tenant's OPA was asked and answered for each OPA dry-run statement, by handle nonce:
    // the decision endpoint records, the dry-run handler takes (decision 25).
    val dryRunResults = new ai.starlake.quack.edge.authz.DryRunResults()
    // Each pool's read-only federated catalogs (decision 24), carried in every handle but the
    // system's: the node refuses any principal's write into them, superusers included. Its source
    // lookup is wired once the supervisor exists; until then no user handle is minted.
    val readOnlyCatalogs = new ai.starlake.quack.edge.authz.FederatedReadOnlyCatalogs()
    // Each pool's session default path, the target of the router's USE prelude, carried in every
    // handle (CONTRACT Addendum 4 item 22). Read from the supervisor, built after the keys: until it
    // is set every handle carries none, and the node admits no secure view read after a USE.
    val usePaths =
      new java.util.concurrent.atomic.AtomicReference[ai.starlake.quack.model.PoolKey => String](
        _ => ""
      )
    // The node-key secret (QOD_NODE_KEY_SECRET, else the control plane's, created on first boot):
    // every node key derives from it, so it must outlive this process and agree across replicas.
    val nodeKeys: ai.starlake.quack.edge.authz.NodeKeys =
      ai.starlake.quack.edge.authz.NodeKeySecret
        .resolve(mgrCfg.nodeAuthz.keySecret, store.jdbcDataSource) match
        case Left(msg)     => sys.error(msg)
        case Right(secret) =>
          new ai.starlake.quack.edge.authz.NodeKeys(
            secret,
            mgrCfg.nodeAuthz.replicaUrl(mgrCfg.port),
            versions = policyVersions,
            creds = servedUserS3,
            issued = Some(issuedHandles),
            minted = Some(mintedHandles),
            paths = key => usePaths.get()(key),
            readOnlyCatalogs = readOnlyCatalogs,
            rowPoliciesEnabled =
              com.typesafe.config.ConfigFactory.load().getBoolean("quack-on-demand.rls.enabled"),
            columnPoliciesEnabled =
              com.typesafe.config.ConfigFactory.load().getBoolean("quack-on-demand.cls.enabled")
          )
    // After the store: the fleet backend claims servers through it (FleetServerStore).
    val backend: QuackBackend = BootFactories.quackBackend(mgrCfg, store, qodNodeBin, nodeKeys)
    val fleetBackend: Option[ai.starlake.quack.ondemand.runtime.FleetQuackBackend] =
      backend match
        case f: ai.starlake.quack.ondemand.runtime.FleetQuackBackend => Some(f)
        case _                                                       => None
    fleetBackend.foreach(f => f.nodeRowExists = id => store.nodeExists(id))
    // Maintenance and branch-merge nodes: the main backend unless fleet mode runs them locally.
    val ephemeralBackend: QuackBackend =
      BootFactories.ephemeralBackend(mgrCfg, backend, qodNodeBin, nodeKeys)
    // HA leader election and cross-replica NOTIFY run against this database.
    val meta      = mgrCfg.defaultMetastore.asMap
    val cpJdbcUrl = PgJdbcUrl.build(meta("pgHost"), meta("pgPort"), meta("dbName"), tls = pgTls)
    // Built early so handlers constructed before runWithMetrics can record audit
    // events; its metrics drop-counter is wired later, drops until then are silent.
    val baseTelemetryStore: TelemetryStore = mgrCfg.telemetry.store match
      case "none" => NoopTelemetryStore
      case _      => new PostgresTelemetryStore(cpJdbcUrl, meta("pgUser"), meta("pgPassword"))
    // Opened here, so a path the manager cannot write refuses the boot instead of dropping every
    // line.
    val fileAuditWriter = Option.when(mgrCfg.telemetry.auditSink == "file") {
      val cfg = mgrCfg.telemetry.auditFile
      try FileAuditWriter(cfg)
      catch
        case scala.util.control.NonFatal(e) =>
          sys.error(s"QOD_AUDIT_FILE_PATH: cannot open ${cfg.path}: $e")
    }
    val stdoutSink = mgrCfg.telemetry.auditSink match
      case "stdout" =>
        Some(new StdoutTelemetrySink(baseTelemetryStore, mgrCfg.telemetry.journalCapacity))
      case "file" =>
        fileAuditWriter.map(w =>
          new StdoutTelemetrySink(
            baseTelemetryStore,
            mgrCfg.telemetry.journalCapacity,
            out = w.append,
            onClosed = () => w.close()
          )
        )
      case _ => None
    val telemetryStore: TelemetryStore = stdoutSink.getOrElse(baseTelemetryStore)
    if telemetryStore.enabled then
      logger.info(s"telemetry: postgres (qodstate_audit), auditSink=${mgrCfg.telemetry.auditSink}")
    else logger.info("telemetry: none (audit log disabled; nothing is recorded)")
    val haOn = mgrCfg.ha.enabled
    // The bounds of the HA lock sessions (the coordinator's and the pool locks'), all multiples of
    // the HA tick: built only under HA, where HaPreconditions checked the tick.
    lazy val haLockSession = LockSession(mgrCfg.ha.leaderRetrySec)
    // Opens against the `postgres` system DB to CREATE/DROP per-tenant-db databases.
    val dbAdmin = PostgresDbAdmin.fromDefaultMetastore(mgrCfg.defaultMetastore.asMap, tls = pgTls)

    // Shared by federationBlobOf, TenantDbHandlers, FederatedSourceHandlers, ManifestHandlers.
    val manifestFedStore: Option[FederatedSourceStore] =
      val dm      = mgrCfg.defaultMetastore
      val jdbcUrl = PgJdbcUrl.build(dm.pgHost, dm.pgPort, dm.dbName, tls = pgTls)
      Some(new FederatedSourceStore(jdbcUrl, dm.pgUser, dm.pgPassword))

    // Best-effort: reports (never fails boot on) a federated alias the naming rule now rejects,
    // so an operator learns about it on restart rather than on their next edit attempt.
    manifestFedStore.foreach(BootPreflight.checkFederatedAliases)
    manifestFedStore.foreach(fs =>
      BootPreflight.warnIcebergSources(fs.sourceNames(FederatedSourceType.IcebergRest))
    )

    // Declared here (rather than just above catalogReaders below) so federationBlobOf can also
    // close over it: both need the supervisor's tenant-db resolution but are themselves inputs to
    // the supervisor's constructor. Empty reference, filled right after the supervisor is built;
    // get() only runs at request time, never during construction.
    val supRef = new java.util.concurrent.atomic.AtomicReference[PoolSupervisor]()

    // ONE builder instance, shared by the spawn-time blob (`federationBlobOf`, what the node
    // actually runs) and the Iceberg attach verifier's re-attach (`buildOne`, what the verifier
    // re-issues onto a live node). These were two separate constructions and they drifted: the
    // verifier's copy omitted `catalogAliasOf`, so it reserved a smaller alias set than the blob
    // deployed to the node, and re-issued an ATTACH the node's own startup script had refused.
    // Sharing the instance makes that drift unrepresentable rather than merely fixed once.
    // The tenant-db's own DuckDB catalog alias. ONE definition, two consumers: the blob builder
    // reserves it so an iceberg source can't claim the name its own tenant-db is ATTACHed under,
    // and the attach verifier takes a declared alias equal to it out of the node-listing match
    // (where it would always look attached, because the tenant-db itself is attached under that
    // name). Mirrors attachedCatalogsOf's resolution below. Null-safe before supRef is filled
    // (construction order) and never throws: a lookup failure just means one fewer reserved
    // alias, not a broken blob.
    // The tenant (its id) a tenant-db belongs to, for providers whose rules or rendered SQL depend
    // on it (FederatedSourceProvider's tenant-aware methods). Same lookup and null-safety as
    // catalogAliasOfDbId below.
    val tenantOfDbId: String => IO[Option[String]] = tdId =>
      IO.delay(Option(supRef.get()).flatMap(_.getTenantDbById(tdId)).map(_.tenantId))

    val catalogAliasOfDbId: String => IO[Option[String]] = tdId =>
      IO.delay(
        Option(supRef.get())
          .flatMap(_.getTenantDbById(tdId))
          .map(td => TenantDb.catalogAlias(td.metastore, td.name))
      )

    val federationBlobBuilder: Option[FederationBlobBuilder] =
      manifestFedStore.map { federatedStore =>
        new FederationBlobBuilder(
          loadEnabled = tdId => IO.blocking(federatedStore.listEnabledSources(tdId)),
          loadSecrets = sid => IO.blocking(federatedStore.listSecrets(sid)),
          resolver = secretResolver,
          catalogAliasOf = catalogAliasOfDbId,
          tenantOf = tenantOfDbId
        )
      }

    val federationBlobOf: String => IO[Option[String]] =
      federationBlobBuilder match
        case Some(builder) => tdId => builder.build(tdId)
        case None          => _ => IO.pure(None)

    // Cached per-tenant-db DuckLake catalog readers (contract in CatalogReaders).
    // Construction cycle with `sup`: readers need the supervisor's metastore
    // resolution, the supervisor's hooks need evict. Broken via supRef, filled
    // right after the supervisor is built; get() only runs at request time.
    val catalogReaderCfg =
      com.typesafe.config.ConfigFactory.load().getConfig("quack-on-demand.catalogReader")
    val catalogReaders: CatalogReaders = new CatalogReaders(
      metastoreOf = (t, td) => supRef.get().effectiveMetastoreFor(t, td),
      idleEvictMin = catalogReaderCfg.getInt("idleEvictMin").toLong,
      sweepIntervalMin = catalogReaderCfg.getInt("sweepIntervalMin").toLong,
      tls = pgTls
    )

    // With HA off the publisher stays a no-op (no NOTIFY, no extra connection), but pool mutations
    // are still serialized per pool, in-process: a scale-down's stop can take seconds (fleet: until
    // the server confirms; K8s: until the pod object is gone; local: the process wait), and an
    // unserialized reconcile pass in that window reads the node as dead and respawns it on the
    // pre-scale target (a scale to 0 undone, a leaked pod or process plus a stray node row). Same
    // contract as the HA advisory lock, without a database.
    val poolLocks =
      if haOn then new PgPoolLocker(cpJdbcUrl, meta("pgUser"), meta("pgPassword"), haLockSession)
      else PoolLocker.inProcess()
    val publisher =
      if haOn then new PgStateChangePublisher(store) else StateChangePublisher.noop
    // Built-in roles/groups for tenants created before they existed (or by any path that bypassed
    // seeding). Must run before the supervisor below snapshots the RBAC graph; it NOTIFYs peers
    // (HA) when it changed anything, so replicas already running pick the new rows up.
    BuiltinRbacBackfill.run(store, publisher)
    // A clientSecretRef stored before changeset 0048 is parked and unused until a write stores a
    // secret source again: report it at ERROR, with the restore step, once per tenant per boot.
    ai.starlake.quack.ondemand.auth.ParkedSecretRefs.report(store.listTenants())
    // The write-time check of a tenant admin's initSql: the local qod-node's --check-init when this
    // manager runs nodes on its host, else none (the node stays the gate).
    val initSqlChecker =
      qodNodeBin.fold(ai.starlake.quack.ondemand.initsql.InitSqlChecker.unavailable)(
        ai.starlake.quack.ondemand.initsql.InitSqlChecker.nodeBinary(_)
      )
    // An initSql a tenant admin wrote (Liquibase 0053 left every earlier one untrusted) runs only
    // under the tenant initSql allowlist: report each that loses statements (or that this manager
    // cannot check), with how a superuser vouches for it. In the background: one check per row.
    locally {
      val snap = store.snapshot()
      // A defaultDatabase naming another catalog than the database's own, stored before writes
      // refused one: ignored (the policy steps qualify with the session path), reported per row.
      ai.starlake.quack.ondemand.DefaultDatabaseReport.report(snap.tenantDbs)
      // Grants and policies naming a non-ASCII cased letter: they now match as DuckDB binds names
      // (ASCII letters folded only), so each is reported for an operator to check (ruling D21).
      scala.util
        .Try(ai.starlake.quack.ondemand.rbac.NonAsciiPolicyNameReport.report(store))
        .failed
        .foreach(e => logger.warn(s"non-ASCII policy name report: ${e.getClass.getSimpleName}"))
      // Row and column policies whose catalog, schema or table is blank: they match no table, and
      // statements of a principal holding one are refused, so each is reported for an operator.
      scala.util
        .Try(ai.starlake.quack.ondemand.rbac.BlankPolicyScopeReport.report(store))
        .failed
        .foreach(e => logger.warn(s"blank policy scope report: ${e.getClass.getSimpleName}"))
      // Policies of one role whose names fold alike, stored before writes compared folded names:
      // the node applies all of them (row policies ORed), so each such role is reported.
      scala.util
        .Try(ai.starlake.quack.ondemand.rbac.PolicyScopeCollisionReport.report(store))
        .failed
        .foreach(e => logger.warn(s"policy scope collision report: ${e.getClass.getSimpleName}"))
      // Stored masks a create or an update would now refuse (most of all one that can raise an
      // error quoting the unmasked value): they keep applying, each reported for an operator.
      scala.util
        .Try(ai.starlake.quack.edge.cls.StoredMaskReport.report(store))
        .failed
        .foreach(e => logger.warn(s"stored mask report: ${e.getClass.getSimpleName}"))
      manifestFedStore.foreach { fs =>
        scala.util
          .Try {
            val sources = snap.tenantDbs.flatMap(td => fs.listSources(td.id).map(td -> _))
            ai.starlake.quack.ondemand.initsql.InitSqlTrustReport.federationLines(sources) ++
              ai.starlake.quack.ondemand.initsql.InitSqlTrustReport.unquotedSecretLines(sources)
          }
          .fold(
            e => logger.warn(s"federated source boot report: ${e.getClass.getSimpleName}"),
            _.foreach(l => logger.warn(l))
          )
      }
      ai.starlake.quack.ondemand.initsql.InitSqlTrustReport
        .report(snap.tenantDbs, snap.pools, initSqlChecker)
        .handleError(e => logger.warn(s"initSql boot report: ${e.getClass.getSimpleName}"))
        .unsafeRunAndForget()(cats.effect.unsafe.implicits.global)
    }
    val moduleEventBus = new ai.starlake.quack.ondemand.module.ModuleEventBus(modules)
    val singletonTasks = new ai.starlake.quack.ondemand.module.SingletonTasksImpl
    // Constructed before the supervisor so its teardown hook can clear a torn-down
    // pool's entries; the FlightSQL router shares the same two instances.
    val placementDirectory =
      new ai.starlake.quack.route.PlacementDirectory(mgrCfg.routing.directoryMaxTables)
    val localityTracker = new ai.starlake.quack.route.LocalityTracker()
    // In-process demand buckets for the autoscale sweep. Fed from the router's
    // StatementExecuted events; drained (and flushed to Postgres) by AutoscaleWiring
    // on every replica, since each edge only sees the statements it served.
    val poolLoadStats = new ai.starlake.quack.route.PoolLoadStats()
    // Per-pool last-activity timestamps for the hibernation sweep. Fed from the
    // router's StatementExecuted events AND the supervisor's PoolResumed events;
    // drained (and flushed to Postgres) by HibernationWiring on every replica.
    // Invariant: its sink is ONLY wired when the hibernation sweep runs, because
    // that sweep's flush is its sole drainer.
    val poolActivity = new ai.starlake.quack.route.PoolActivity()
    val supEvents    =
      if mgrCfg.hibernation.enabled then
        ai.starlake.quack.spi.ManagerEventSink.fanout(poolActivity.sink, moduleEventBus.sink)
      else moduleEventBus.sink
    val sup = new PoolSupervisor(
      backend,
      tracker,
      store,
      mgrCfg.defaultMetastore.asMap,
      dbAdmin,
      federationBlobOf,
      federatedTenantDbIds = () => manifestFedStore.map(s => s.tenantDbIdsWithSources()),
      federatedSourceAliases = () =>
        manifestFedStore.toList.flatMap(s =>
          s.tenantDbIdsWithSources()
            .toList
            .flatMap(id => s.listEnabledSources(id).map(id -> _.alias))
        ),
      onTenantDbDeleted = catalogReaders.evict,
      onTenantDbChanged = catalogReaders.evict,
      onPoolTeardown = key => { placementDirectory.clear(key); localityTracker.clear(key) },
      locks = poolLocks,
      publish = publisher,
      events = supEvents,
      managedStore = Option.when(mgrCfg.managedObjectStore.enabled)(mgrCfg.managedObjectStore),
      sharedPolicyVersions = Some(policyVersions),
      sharedUserS3 = Some(userS3),
      drainTimeout = scala.concurrent.duration.DurationInt(mgrCfg.poolDrainTimeoutSec).seconds,
      duckLakeInitializer = (meta, encrypted, createMissing) =>
        DuckLakeInitializer.initBlockingWithTls(meta, encrypted, createMissing, pgTls)
    )
    supRef.set(sup)
    supervisorRef.set(Some(sup))
    usePaths.set(key => sup.get(key).flatMap(FlightSqlRouter.usePath).getOrElse(""))
    readOnlyCatalogs.wire(
      ai.starlake.quack.edge.authz.FederatedReadOnlyCatalogs.sourcesOf(
        key => sup.findTenantDb(key.tenant, key.tenantDb).map(_.id),
        manifestFedStore.map(fedStore => fedStore.listSources)
      )
    )
    // The tenants' local folders, the users' S3 scopes and every database data folder, read live
    // (decisions 15, 18, 23): the decision pipeline's and the credential handlers' rules.
    val locationRules = BootFactories.locationRules(mgrCfg, sup, store)
    denySet.set(locationRules.foldersAgainstUser)
    sup.dataFolderDenySet = () => locationRules.dataFolders()
    // A column mask whose result has another type than its column's makes the column unreadable
    // on qod-node: refused when it is written, where the tenant's catalogs show the column.
    sup.maskTypeRefusal = (tenant, policy) =>
      ai.starlake.quack.edge.cls.MaskTypeReport
        .refusalOf(tenant, policy, store, sup, catalogReaders.get)
    // Fleet mode: the pool listing shows each node's server and its liveness.
    fleetBackend.foreach { fb =>
      sup.serverLivenessAll =
        () => ai.starlake.quack.ondemand.api.FleetHandlers.livenessByName(store, fb)
    }

    // Tenants whose authConfig carries their provider's public client fields get a per-tenant
    // bearer authenticator (no secret involved); the others fall back to the manager-wide
    // quack-flightsql.auth.<provider> block.
    val tenantOidcRegistry = new ai.starlake.quack.edge.auth.TenantOidcRegistry(
      loadTenant = id => sup.getTenantById(id),
      roleClaim = authCfg.roleClaim
    )
    val authService = new AuthenticationService(
      authCfg,
      authCfg.jwt.secretKey,
      Some(tenantOidcRegistry),
      lockout = mgrCfg.auth.lockout,
      lockoutStore = Some(userStore)
    )

    def catalogReader(tenant: String, tenantDb: String): DuckLakeCatalogReader =
      catalogReaders.get(tenant, tenantDb)

    val dbHealth = new CachedDbHealth(() => store.ping())
    val health   = new HealthHandler(sup, () => dbHealth.healthy())

    val sessionTokens = new SessionTokenStore(
      secret = mgrCfg.auth.management.sessionJwtSecret,
      maxLifetime = scala.concurrent.duration.DurationInt(mgrCfg.sessionIdleTtlSec).seconds,
      onRevoke = (jti, exp) =>
        // Best-effort: a Postgres blip during logout must never throw out of
        // revoke(); the local in-process denylist stays authoritative.
        try
          store.insertRevokedJti(jti, exp)
          store.notifyListeners("qod_revocation", s"$jti|${exp.getEpochSecond}")
        catch
          case t: Throwable =>
            logger.warn(
              s"onRevoke: persisting/notifying revocation of jti=$jti failed " +
                s"(${t.getClass.getSimpleName}: ${t.getMessage}); local denylist still authoritative"
            )
    )

    // The one credential resolver (session JWT, then PAT) behind every scope and session lookup
    // below: it also ends a staff session whose row stopped qualifying (issue #274).
    val credentialScopes = new ai.starlake.quack.ondemand.auth.CredentialScopes(
      sessionTokens,
      Some(patAuthenticator),
      sup.staffPrincipal
    )
    // A session JWT only, checked live like every other lookup: for the seams documented to
    // resolve no PAT (a module's sessionOf; RestCaller, which resolves a PAT itself, with its
    // restriction and id).
    val jwtSessionOf: String => Option[ai.starlake.quack.ondemand.api.SessionTokenStore.Session] =
      t => if t.startsWith(PatStore.TokenPrefix) then None else credentialScopes.sessionOf(t)

    // A PAT bearer must attribute to its real owner, not fall through to the
    // anonymous actor: session lookup first, PAT second. Attribution only, so it reads the
    // credential as presented, without the staff row check.
    // patIdOf feeds pat_id on every audit.rest(apiKey, ...) call site (dozens,
    // across the REST handlers the MCP admin tools curry the raw PAT bearer
    // into) with zero call-site changes.
    val auditRecorder = new AuditRecorder(
      telemetryStore,
      sessionLookup = t => sessionTokens.get(t).orElse(patAuthenticator.sessionOf(t)),
      patIdOf = t => patAuthenticator.resolve(t).map(_.patId)
    )

    // Starlake SSO handoff ticket store. Process-local and cheap; constructed unconditionally
    // (like sessionTokens' denylist) even though the endpoints it backs are only mounted when
    // the integration is on -- see ManagementAuthConfig.slIntegrationOn. No redeem-side rate
    // limiter: the endpoint is public/unauthenticated, so a limiter keyed on the caller-supplied
    // ticket string would itself be an unbounded, attacker-fed memory-retention vector while a
    // 128-bit single-use 60s-TTL ticket is already infeasible to brute force without one.
    val ssoTicketStore = new SsoTicketStore()

    // Declared here (rather than beside its verifier below) so both the node and federated-source
    // REST responses can read from it: NodeInfo.catalogAttachFailures needs it right away, and
    // IcebergAttachVerifier (further down, once adapter/manifestFedStore exist) writes into this
    // same instance.
    val attachRegistry = new ai.starlake.quack.ondemand.federation.iceberg.AttachStatusRegistry()

    val pools = new PoolHandlers(
      sup,
      tracker,
      engineStatsTracker,
      mgrCfg.k8s.podTemplateEnabled,
      autoscaleHardCap = mgrCfg.autoscale.hardCap,
      audit = auditRecorder,
      initSqlChecker = initSqlChecker,
      attachFailuresOf = (nodeId, startedAt) =>
        attachRegistry
          .failuresFor(nodeId, startedAt.toEpochMilli)
          .map(f =>
            ai.starlake.quack.ondemand.api.CatalogAttachFailureDto(
              alias = f.alias,
              error = f.error,
              at = f.at.toString,
              attempts = f.attempts
            )
          )
    )
    val nodes = new NodeHandlers(sup, tracker, store, publisher, audit = auditRecorder)
    val tagHandlers: Option[ai.starlake.quack.ondemand.api.TagHandlers] = Some(
      new ai.starlake.quack.ondemand.api.TagHandlers(
        sup,
        store,
        snapshotExists = (t, td, id) => catalogReader(t, td).snapshotExists(id),
        snapshotsExist = (t, td, ids) => catalogReader(t, td).snapshotsExist(ids),
        audit = auditRecorder
      )
    )

    def tenantDbKindOf(
        tenant: String,
        tenantDb: String
    ): Option[ai.starlake.quack.model.TenantDbKind] =
      sup.findTenantDb(tenant, tenantDb).map(_.kind)

    // The node-held catalog (duckdb-file / memory) is read through the routed executor, built
    // further down (after the router); until it is set every read is "manager starting".
    val nodeCatalogQuery = new java.util.concurrent.atomic.AtomicReference[
      (ai.starlake.quack.model.PoolKey, String) => IO[
        Either[RouterFailure, List[List[io.circe.Json]]]
      ]
    ]((_, _) => IO.pure(Left(RouterFailure.Unavailable("the manager is starting, retry shortly"))))
    val nodeCatalog = new ai.starlake.quack.ondemand.catalog.RoutedNodeCatalog(
      pickPool = (t, td) => PoolPicks.readPoolKey(sup, t, td),
      aliasOf = (t, td) =>
        ai.starlake.quack.ondemand.catalog.NodeCatalog.aliasFor(
          tenantDbKindOf(t, td).getOrElse(ai.starlake.quack.model.TenantDbKind.DuckDbFile),
          TenantDb.catalogAlias(sup.effectiveMetastoreFor(t, td), td)
        ),
      query = (key, sql) => nodeCatalogQuery.get()(key, sql),
      // A browse wakes a suspended pool, which the router holds for up to resumeHoldTimeoutSec.
      timeoutSec = mgrCfg.catalog.previewTimeoutSec + edgeCfg.resumeHoldTimeoutSec.toInt
    )

    val catalogHandlers: Option[CatalogHandlers] =
      Some(
        new CatalogHandlers(
          catalogReader,
          sup,
          store,
          tenantDbKindOf,
          nodeCatalog = Some(nodeCatalog),
          audit = auditRecorder,
          auditReads = mgrCfg.catalog.auditCatalogReads
        )
      )

    val catalogHistoryHandlers: Option[ai.starlake.quack.ondemand.api.CatalogHistoryHandlers] =
      Some(
        new ai.starlake.quack.ondemand.api.CatalogHistoryHandlers(
          catalogReader,
          sup,
          tenantDbKindOf,
          audit = auditRecorder,
          auditReads = mgrCfg.catalog.auditCatalogReads
        )
      )

    if mgrCfg.requireEncryption then
      logger.info("encryption at rest is REQUIRED for new databases (QOD_REQUIRE_ENCRYPTION=true)")

    val tenantDbs = new TenantDbHandlers(
      sup,
      manifestFedStore,
      catalog = catalogHandlers,
      audit = auditRecorder,
      managedEnabled = mgrCfg.managedObjectStore.enabled,
      requireEncryption = mgrCfg.requireEncryption,
      initSqlChecker = initSqlChecker
    )

    // REST surface only; the scheduler + drain-loop fibers start later with the duty fibers.
    val maintenanceHandlers: Option[ai.starlake.quack.ondemand.api.MaintenanceHandlers] = Some(
      new ai.starlake.quack.ondemand.api.MaintenanceHandlers(
        sup,
        store,
        audit = auditRecorder
      )
    )

    val stmtHistory =
      new ai.starlake.quack.edge.StatementHistoryStore(serverOf = sup.serverOfNode)
    val activeStatements   = new ActiveStatementRegistry()
    val activeStmtHandlers = new ai.starlake.quack.ondemand.api.ActiveStatementHandlers(
      activeStatements,
      stmtHistory,
      store,
      haEnabled = haOn,
      audit = auditRecorder
    )

    // Leader elector + LISTEN dispatcher, present only under HA. Topology/RBAC
    // NOTIFYs re-restore the supervisor cache and reseed the revocation denylist.
    val haWiring = HaRuntimeWiring { onAcquired =>
      Option.when(haOn) {
        def refreshFromStore(): Unit =
          sup.restore()
          sessionTokens.seedRevoked(store.listRevokedJti())
        new HaCoordinator(
          cpJdbcUrl,
          meta("pgUser"),
          meta("pgPassword"),
          haLockSession,
          handlers = Map(
            "qod_topology"   -> (_ => refreshFromStore()),
            "qod_rbac"       -> (_ => refreshFromStore()),
            "qod_revocation" -> { payload =>
              payload.split('|') match
                case Array(jti, epoch) =>
                  sessionTokens.addRevoked(jti, java.time.Instant.ofEpochSecond(epoch.toLong))
                case _ => refreshFromStore()
            },
            ai.starlake.quack.ondemand.api.KillBroadcast.Channel -> (payload =>
              activeStmtHandlers.onKillBroadcast(payload)
            ),
            ai.starlake.quack.ondemand.api.PatKillBroadcast.Channel -> (payload =>
              activeStmtHandlers.onPatKillBroadcast(payload)
            )
          ),
          onAcquired = onAcquired
        )
      }
    }
    val coordinator = haWiring.coordinator
    // Starlake SSO integration: SL_ENABLED alone does nothing without SL_URL to hand the
    // browser off to. Warn rather than refuse to boot -- unlike the lockout/SMTP gate, a
    // misconfigured SSO integration only disables a menu link and two endpoints, not a whole
    // auth path.
    if mgrCfg.auth.management.slEnabled && mgrCfg.auth.management.slUrl.isEmpty then
      logger.warn(
        "SL_ENABLED=true but SL_URL is empty; the Starlake menu and logout callback are disabled"
      )
    DuckDbExtensionSource.fromEnv.dir.foreach { d =>
      logger.warn(
        s"${DuckDbExtensionSource.EnvVar}=$d: the manager's DuckDB loads extensions from this " +
          "directory with allow_unsigned_extensions on. Use only for the DuckDB pre-release " +
          "toolchain or an air-gapped mirror you control."
      )
    }
    // Management-plane auth wiring; component contracts in ManagementAuthWiring.
    val mgmtAuth = ManagementAuthWiring.build(
      mgrCfg,
      authCfg,
      loadTenant = id => sup.getTenantById(id)
    )
    val grantsForIdentity: GrantsLookup =
      (realm, identity, email) => userStore.grantsForIdentity(realm, identity, email)
    // Best-effort logout callback to Starlake, only wired when the SSO integration is on --
    // otherwise NoopStarlakeNotifier keeps logout free of any Starlake dependency.
    val starlakeNotifier: StarlakeNotifier =
      if mgrCfg.auth.management.slIntegrationOn then
        new HttpStarlakeNotifier(mgrCfg.auth.management.slUrl)
      else NoopStarlakeNotifier
    val authHandlers = new AuthHandlers(
      authService = authService,
      tokens = sessionTokens,
      identitySource = mgmtAuth.identitySource,
      tenantDisabled = sup.tenantDisabled,
      grantsForIdentity = grantsForIdentity,
      authModeResolver = mgmtAuth.authModeResolver,
      cookieSecureOverride = mgmtAuth.cookieSecureOverride,
      cookiePath = mgrCfg.auth.management.sessionCookiePath,
      // Let operators log in with either the tenant id or its display name.
      resolveTenant = (raw: String) => sup.getTenantById(raw).orElse(sup.getTenant(raw)).map(_.id),
      oidc = mgmtAuth.oidcSso,
      sqlToken = mgmtAuth.sqlToken,
      audit = auditRecorder,
      events = moduleEventBus.sink,
      changePasswordStore = Some(userStore),
      ssoTickets = ssoTicketStore,
      starlakeNotifier = starlakeNotifier,
      patSessionOf = patAuthenticator.sessionOf,
      enrichSession = credentialScopes.enrich
    )

    // Public password-recovery handler. The reset token reuses the SESSION JWT
    // secret (short-lived, fingerprint-bound, distinct claims shape -> no
    // cross-use risk); one secret to manage.
    val resetTokens = new ai.starlake.quack.ondemand.api.ResetTokenStore(
      mgrCfg.auth.management.sessionJwtSecret
    )
    if mgrCfg.publicBaseUrl.trim.isEmpty then
      logger.warn(
        "QOD_PUBLIC_BASE_URL is not set: password-reset links will be host-relative " +
          "(/ui/reset-password?...). Set it to the browser-visible manager origin before " +
          "exposing password recovery behind a proxy."
      )
    val passwordResetHandlers = new ai.starlake.quack.ondemand.api.PasswordResetHandlers(
      users = userStore,
      tokens = resetTokens,
      mail = mailSender,
      // Same tenant resolution as login: id or display name -> surrogate id.
      resolveTenant = (raw: String) => sup.getTenantById(raw).orElse(sup.getTenant(raw)).map(_.id),
      publicBaseUrl = mgrCfg.publicBaseUrl.trim
    )
    // Self-service personal access tokens. Identity comes from the session JWT and
    // is resolved to the owning qodstate_user row id, which is what qodstate_pat
    // keys (and FKs) on.
    val patHandlers = new ai.starlake.quack.ondemand.api.PatHandlers(
      pats = patStore,
      sessions = sessionTokens,
      // The whole row, not just its id: a disabled owner must be refused at MINT
      // time too, not only when the resulting token is used.
      userOf = (tenant, username) => store.findUser(tenant, username),
      audit = auditRecorder,
      maxDepth = mgrCfg.pat.maxDepth,
      // Revocation also kills: this replica synchronously, the others via qod_pat_kill.
      killStatements = ids => activeStmtHandlers.killByPats(ids),
      broadcastKill = ids =>
        if haOn then
          ai.starlake.quack.ondemand.api.PatKillBroadcast
            .encodeBatches(ids)
            .foreach(payload =>
              store
                .notifyListeners(ai.starlake.quack.ondemand.api.PatKillBroadcast.Channel, payload)
            )
    )
    val historyHandlers    = new StatementHistoryHandlers(stmtHistory, sup)
    val auditHandlers      = new ai.starlake.quack.ondemand.api.AuditHandlers(telemetryStore)
    val historyApiHandlers = new ai.starlake.quack.ondemand.api.HistoryHandlers(telemetryStore)
    val usageHandlers      = new ai.starlake.quack.ondemand.api.UsageHandlers(telemetryStore)
    // One composed bearer lookup (session JWT first, then PAT) shared by every
    // handler that needs the caller's identity, not just its scope.
    val bearerSessionOf
        : String => Option[ai.starlake.quack.ondemand.api.SessionTokenStore.Session] =
      credentialScopes.sessionOf
    val sessions       = new SessionRegistry
    val arrowAllocator = new org.apache.arrow.memory.RootAllocator()
    // The native client is the only client; the boot gate above already refused a platform
    // where it cannot load.
    val client  = new QuackHttpClient(arrowAllocator, nodeLeaseSec = mgrCfg.nodeLeaseSec)
    val adapter = new QuackHttpAdapter(client, tracker, nodeKeys)

    // The first successful probe of a node also runs CREATE SCHEMA IF NOT EXISTS
    // so the pool's default schema exists before wrapWithDefaultSchema ever
    // prepends `USE <db>.<schema>`. Self-healing: a failed first probe is not
    // recorded, so the next tick retries the (idempotent) CREATE. The probe prunes it to the nodes
    // it listed after every tick (afterTick below).
    val schemaInited = new ai.starlake.quack.edge.adapter.SchemaInitFlags

    // A node that refuses the manager's session handles (a key from another node-key secret, a
    // clock out of bounds) fails every statement Transient and stays unhealthy: its probe names the
    // likely cause once, until the node passes again.
    val handleRefusals = new HandleRefusalWarnings

    // Reads one node's attached catalogs. Decoding (batch draining, schema-only first batch,
    // close-on-every-path) lives in IcebergAttachVerifier.decodeCatalogNames, which is unit
    // tested; this is wiring only. Fail-soft: any surprise becomes a Left, never an exception.
    // A read the health loop sends after a healthy probe: bounded like the probe (systemRead).
    def nodeCatalogs(n: RunningNode): IO[Either[String, Set[String]]] =
      adapter
        .systemRead(n, "SELECT database_name FROM duckdb_databases()")
        .map {
          case QuackResponse.Failed(err, _)     => Left(err.toString)
          case QuackResponse.Ok(rows, _, close) =>
            ai.starlake.quack.ondemand.federation.iceberg.IcebergAttachVerifier
              .decodeCatalogNames(rows, close)
        }
        .handleError(t => Left(t.getMessage))

    // Both halves come from the same `manifestFedStore`, so this is all-or-nothing in practice;
    // zipping says so to the compiler instead of re-deriving a second builder here.
    val attachVerifier = manifestFedStore.zip(federationBlobBuilder).map { (fedStore, builder) =>
      new ai.starlake.quack.ondemand.federation.iceberg.IcebergAttachVerifier(
        sourcesOf = key =>
          sup.findTenantDb(key.tenant, key.tenantDb) match
            case Some(td) => IO.blocking(fedStore.listEnabledSources(td.id))
            case None     =>
              // Distinguish "lookup failed" from "nothing declared": a missing tenant-db here
              // is a cache-population race, not proof the pool has no Iceberg source, and must
              // not latch the node. IO.raiseError routes it through verify's own Left arm.
              IO.raiseError(
                new NoSuchElementException(
                  s"no tenant-db for ${key.tenant}/${key.tenantDb}"
                )
              ),
        // Same `catalogAliasOfDbId` the blob builder reserves with, so the verifier and the
        // deployed blob cannot disagree about which name belongs to the tenant-db itself. Reached
        // only after `sourcesOf` succeeded, which already required this same tenant-db lookup, so
        // the None arm here is a cache race, not a normal state.
        ownCatalogAliasOf = key =>
          sup.findTenantDb(key.tenant, key.tenantDb) match
            case Some(td) => catalogAliasOfDbId(td.id)
            case None     => IO.pure(None),
        renderOne = src => builder.buildOne(src),
        // Bounded like every request of the health loop, which runs the verifier after a healthy
        // probe: a node that stops answering mid re-attach cannot hold the check.
        runOnNode = (n, sql) =>
          adapter
            .systemRead(n, sql)
            .map {
              case QuackResponse.Ok(_, _, close) => close(); Right(())
              case QuackResponse.Failed(err, _)  => Left(err.toString)
            },
        listCatalogs = nodeCatalogs,
        // The SAME enumeration the health probe itself ticks over (see `healthProbe.start`
        // below), so the registry is reconciled against the supervisor's own view of the fleet
        // rather than against a second list that could disagree with it.
        liveNodes = () => sup.list().flatMap(_.nodes),
        registry = attachRegistry
      )
    }

    // Whether `n` is still the process its pool lists: an answer from a process a peer replaced
    // under the same id is dropped. One pool's nodes, not every node of the manager.
    val listedNow: RunningNode => Boolean =
      n => sup.get(n.poolKey).exists(_.nodes.exists(_.sameProcessAs(n)))
    val healthProbe = new HealthProbe(
      tracker,
      recordsPids = backend.recordsPids,
      pingFn = n => {
        val initSql =
          if schemaInited.done(n.nodeId) then None
          else
            sup.get(n.poolKey).flatMap { st =>
              Option(TenantDb.catalogAlias(st.metastore)).filter(_.nonEmpty).map { db =>
                val schema = st.metastore
                  .get("schemaName")
                  .filter(_.nonEmpty)
                  .getOrElse("main")
                s"CREATE SCHEMA IF NOT EXISTS $db.$schema"
              }
            }
        val probeSql = initSql.map(s => s"$s; SELECT 1").getOrElse("SELECT 1")
        // tracker still holds the PREVIOUS tick's healthy flag here: HealthProbe.start only
        // records the verdict after this pingFn IO completes, so reading it
        // now is a transition check (was healthy, now failing) without restructuring HealthProbe
        // to expose one itself. A node never checked counts as healthy: its first probe failing is
        // the transition (an encrypted database's key mismatch fails the node's first probe).
        val wasHealthy = { val l = tracker.snapshot(n); l.healthy || l.awaitsCheck }
        adapter.healthProbe(n, probeSql, backend.allowsLocalFiles).map { verdict =>
          val ok = verdict.healthy
          if ok && initSql.isDefined then schemaInited.markDone(n.nodeId)
          handleRefusals.warning(n.nodeId, verdict).foreach(w => logger.warn(w))
          // An encrypted database that fails its probe is most likely a key mismatch, which looks
          // exactly like the orphaned-node-port failure. Name the likely cause once per
          // healthy-to-unhealthy transition (not on every tick of a still-unhealthy node) so the
          // operator is not sent down the wrong path and a permanently key-mismatched node
          // doesn't spam the log every healthCheckIntervalSec forever. Only a probe that failed on
          // its own can be that: a node that refuses the manager's session handles (the warning
          // above), or runs a statement without one (the canary's ERROR), is unhealthy for a
          // reason of its own and is never blamed on the database key.
          val probeFailed = verdict match
            case ProbeVerdict.Failed(_) => true
            case _                      => false
          if probeFailed && wasHealthy && sup
              .get(n.poolKey)
              .exists(_.metastore.get("encrypted").contains("true"))
          then
            logger.warn(
              s"node ${n.nodeId} is unhealthy and its database is encrypted: for kind=duckdb-file " +
                "an ENCRYPTION_KEY that does not match the file fails the boot ATTACH, which " +
                "presents identically to an occupied node port"
            )
          verdict
        }
      },
      interval = scala.concurrent.duration.DurationInt(mgrCfg.healthCheckIntervalSec).seconds,
      // The per-node maps only the probe writes follow the nodes it lists, on every replica (a
      // follower keeps reading the authz counters it does not export, so they are pruned here
      // too, not only on a leader's scrape).
      afterTick = live => {
        engineStatsTracker.retain(live)
        schemaInited.retain(live)
        nodeAuthzStats.retain(live)
      },
      // Piggyback the engine-stats scrape, the Iceberg attach verifier and the node's
      // authorization counters (decision 26: after the probe and its canary, on a connection of
      // their own) on each healthy tick; all are fail-soft (HealthProbe swallows onHealthy errors,
      // so none can flip the health flag; authzStats itself never raises and logs at DEBUG). A
      // sample is kept under the node's id only while the pool still lists the process it came
      // from and the tracker still describes that process as the one its probe measured last, in
      // one step with the probe's write of a new process: a peer can restart the node elsewhere
      // while these reads are out, and the old process's late sample must not land after the new
      // one's (its counters would read as a restart and count again).
      onHealthy = n =>
        def publish(f: => Unit): Unit =
          if listedNow(n) then tracker.whileMeasured(n)(f)
          ()
        adapter
          .engineStats(n)
          .map(_.foreach(st => publish(engineStatsTracker.update(n.nodeId, st)))) *>
          attachVerifier.fold(IO.unit)(_.verify(n).handleErrorWith(_ => IO.unit)) *>
          adapter
            .authzStats(n)
            .map(_.foreach(st => publish(nodeAuthzStats.update(n.nodeId, st))))
    )

    def runWithMetrics(
        metricsReg: MetricsRegistry,
        metricsEndpoint: MetricsEndpoint,
        stmtInstruments: StatementInstruments
    ): IO[Unit] =
      val classifier = EdgeRewriters.statementClassifier()
      // ONE OPA authorizer per manager (one decision cache; each of its calls runs in a client of
      // its own, see BoundedHttp), shared by the decision pipeline below, the handshake and the
      // admin dry-run.
      val opaDecisions = new ai.starlake.quack.edge.opa.OpaDecisionCache(opaCfg.cacheTtlSec)
      // Every bounded authorization cache reports its size, hits, misses, evictions and capacity
      // (cache_*{cache=...}, qod_cache_capacity{cache=...}), on every replica: each is this
      // replica's own.
      mintedHandles.bindMetrics(metricsReg.composite)
      issuedHandles.bindMetrics(metricsReg.composite)
      dryRunResults.bindMetrics(metricsReg.composite)
      sup.bindEffectiveSetCacheMetrics(metricsReg.composite)
      opaDecisions.bindMetrics(metricsReg.composite)
      // The leader duties, once per leadership term (see haRuntime below), and their gauges:
      // qod_ha_reconcile_waiting and qod_ha_leader_term, this replica's own.
      haWiring.bindMetrics(metricsReg.composite)
      val opaAuthorizer = new ai.starlake.quack.edge.opa.OpaAuthorizer(
        opaCfg,
        new ai.starlake.quack.edge.opa.OpaClient(
          opaCfg.timeoutMs,
          ai.starlake.quack.edge.opa.OpaClient.jdkPost(opaCfg.timeoutMs)
        ),
        opaDecisions,
        new ai.starlake.quack.observability.metrics.OpaInstruments(metricsReg.composite)
      )
      // Handshake gate 4 for opa tenants; wired before any edge starts so no handshake ever sees
      // an unwired supervisor (which would refuse opa tenants as Unavailable).
      sup.wireOpa(opaAuthorizer)
      val tenantLocationHandlers = new ai.starlake.quack.ondemand.api.TenantLocationHandlers(
        sup,
        mgrCfg.tenantFiles.rootOpt,
        auditRecorder
      )
      // The node decision pipeline and its endpoint (POST /api/internal/authz/decide, served by
      // the node verdict listener), sharing the one OPA authorizer.
      val authzDecider =
        BootFactories.authzDecider(sup, opaCfg, opaAuthorizer, locationRules)
      val decideRoute =
        new ai.starlake.quack.edge.authz.DecideRoute(
          nodeKeys,
          mintedHandles,
          authzDecider,
          dryRunResults,
          // The USE prelude a dry run lets run: the path NodeKeys carries in every handle.
          key => usePaths.get()(key),
          new ai.starlake.quack.observability.metrics.AuthzInstruments(metricsReg.composite)
        )
      // Runs after sup.restore() (tenants are loaded by then): an OPA-mode tenant with no URL
      // anywhere has every decision refused, which is fail-closed but worth shouting about.
      def warnOpaTenantsWithoutUrl(): Unit =
        sup
          .listTenants()
          .filter(t => t.acl.isOpa(opaCfg.defaultMode) && t.acl.effectiveUrl(opaCfg.url).isEmpty)
          .foreach(t =>
            logger.warn(
              s"tenant '${t.id}' is in OPA mode but has no OPA URL (set QOD_OPA_URL or the " +
                "tenant's opaUrl); every decision for it will be refused"
            )
          )
      // Retained for historical-name checks; native CLS does not enumerate columns here.
      val columnCatalog       = EdgeRewriters.columnCatalog(sup, catalogReaders.get)
      val protectedWriteGuard = EdgeRewriters.protectedWriteGuard(columnCatalog)

      // SQL admin dialect (GRANT/REVOKE, ROW/COLUMN POLICY, ALTER GROUP, admin SHOW forms)
      // answered at the FlightSQL edge. Off restores the pre-feature fail-closed denial of
      // these statements (the claim step in FlightSqlRouter.execute is simply never wired).
      val sqlAdminEnabled =
        com.typesafe.config.ConfigFactory.load().getBoolean("quack-on-demand.sqlAdmin.enabled")
      val undropStatement =
        new java.util.concurrent.atomic.AtomicReference[
          ai.starlake.quack.edge.admin.AdminStatementExecutor.UndropFn
        ](null)
      val adminExecutor =
        Option.when(sqlAdminEnabled)(
          new ai.starlake.quack.edge.admin.AdminStatementExecutor(
            sup,
            createUserFn = (tenantId, username, password, kind, memberships) =>
              sup.createUser(
                tenant = Some(tenantId),
                username = username,
                password = password,
                kind = kind,
                userStore = userStore,
                // From the dialect's ROLES / GROUPS clauses; an absent clause is None and
                // the supervisor applies the built-in default for it.
                memberships = memberships,
                failIfExists = true
              ),
            // Same per-(tenant, username) rotation path REST user/update uses
            // (PoolSupervisor.updateUserPassword, which clears failed_attempts /
            // locked_at as part of the password write) - resolved by username
            // since the dialect never carries a userId.
            alterPasswordFn = (tenantId, username, newPassword) =>
              IO.blocking(sup.findUser(Some(tenantId), username)).flatMap {
                case None =>
                  IO.pure(
                    Left(
                      ai.starlake.quack.ondemand.SupervisorError
                        .NotFound(s"user not found: $username")
                    )
                  )
                case Some(u) =>
                  sup
                    .updateUserPassword(u.id, Some(newPassword), None, userStore)
                    .map(_.map(_ => ()))
              },
            // enabled-only rewrite through the same updateUserPassword path REST user/update's
            // lock/unlock uses - no password, no mustChangePassword, so the credential and that
            // flag are untouched. The UserStore argument is required by the method's signature
            // but is only consulted when a password accompanies the call, so it is unused here.
            setUserEnabledFn = (tenantId, username, enabled) =>
              IO.blocking(sup.findUser(Some(tenantId), username)).flatMap {
                case None =>
                  IO.pure(
                    Left(
                      ai.starlake.quack.ondemand.SupervisorError
                        .NotFound(s"user not found: $username")
                    )
                  )
                case Some(u) =>
                  sup
                    .updateUserPassword(u.id, None, None, userStore, enabled = Some(enabled))
                    .map(_.map(_ => ()))
              },
            // Flag-only rewrite through the same updateUserPassword path, mirroring
            // setUserEnabledFn above: no password, so the needRewrite branch persists
            // mustChangePassword = true against the row's EXISTING hash rather than
            // requiring a fresh credential (PoolSupervisor.updateUserPassword's
            // needRewrite/guard were extended for exactly this call shape).
            requirePasswordChangeFn = (tenantId, username) =>
              IO.blocking(sup.findUser(Some(tenantId), username)).flatMap {
                case None =>
                  IO.pure(
                    Left(
                      ai.starlake.quack.ondemand.SupervisorError
                        .NotFound(s"user not found: $username")
                    )
                  )
                case Some(u) =>
                  sup
                    .updateUserPassword(
                      u.id,
                      None,
                      None,
                      userStore,
                      mustChangePassword = Some(true)
                    )
                    .map(_.map(_ => ()))
              },
            audit = auditRecorder,
            // UNDROP TABLE runs through the catalog undrop handlers, built after the router they
            // execute on: bound below, once they exist (unwired until then fails closed).
            undropFn = (connectionId, user, poolKey, eff, schema, table, asName) =>
              Option(undropStatement.get()) match
                case Some(fn) => fn(connectionId, user, poolKey, eff, schema, table, asName)
                case None     =>
                  ai.starlake.quack.edge.admin.AdminStatementExecutor
                    .unwiredUndrop(connectionId, user, poolKey, eff, schema, table, asName)
          )
        )
      if !sqlAdminEnabled then
        logger.info("SQL admin dialect is DISABLED (quack-on-demand.sqlAdmin.enabled=false)")

      val journalDropped: Int => Unit = n =>
        metricsReg.composite
          .counter("qod_journal_dropped_total", "table", "audit")
          .increment(n.toDouble)
      val journalStatementDropped: Int => Unit = n =>
        metricsReg.composite
          .counter("qod_journal_dropped_total", "table", "stmt_history")
          .increment(n.toDouble)
      val eventJournal =
        new EventJournal(
          telemetryStore,
          mgrCfg.telemetry.journalCapacity,
          onDrop = journalDropped,
          onStatementDrop = journalStatementDropped
        )
      auditRecorder.onDropCounter(journalDropped)
      stdoutSink.foreach(_.onDropCounter { n =>
        metricsReg.composite
          .counter("qod_journal_dropped_total", "table", mgrCfg.telemetry.auditSink)
          .increment(n.toDouble)
      })
      fileAuditWriter.foreach { w =>
        val deleted = io.micrometer.core.instrument.Counter
          .builder("qod_audit_file_deleted_total")
          .description("Rotated audit files deleted at the rotation cap, perhaps before shipping")
          .register(metricsReg.composite)
        w.onDeleted(() => deleted.increment())
      }

      // Per-pool attached-catalogs lookup for ACL resolution, cached 60s per PoolKey and
      // dropped at once by a federated-source write (federatedSourceCaches below), so a new
      // alias is known on the next statement. Disabled sources are included deliberately: their
      // alias stays ATTACHed on running nodes until the pool recycles, and excluding it would
      // re-open the two-part-name bypass. The set reflects what MAY be attached on any node of
      // the pool.
      val attachedCatalogs = new ai.starlake.quack.edge.authz.AttachedCatalogs(key =>
        val builtins = ai.starlake.quack.model.DuckDbCatalogs.Builtins
        val dbName   =
          TenantDb.catalogAlias(sup.effectiveMetastoreFor(key.tenant, key.tenantDb), key.tenantDb)
        val aliases = (sup.findTenantDb(key.tenant, key.tenantDb), manifestFedStore) match
          case (Some(td), Some(fedStore)) =>
            fedStore.listSources(td.id).map(_.alias).toSet
          case _ => Set.empty[String]
        builtins + dbName ++ aliases
      )
      val attachedCatalogsOf: ai.starlake.quack.model.PoolKey => Set[String] =
        attachedCatalogs.of
      // The two per-pool caches a federated source feeds: a stored source write drops them for
      // its tenant-db's pools on this replica, and every restore (a peer's qod_topology NOTIFY,
      // the periodic snapshot refresh, a manifest import) drops all of them (Task 11 addendum 7).
      val federatedSourceCaches = new ai.starlake.quack.edge.authz.FederatedSourceCaches(
        readOnlyCatalogs,
        attachedCatalogs,
        sup.getTenantDbById
      )
      sup.onRestore(() => federatedSourceCaches.clear())

      // The pool's session path, so the routing parser resolves unqualified table refs the way
      // the node's USE prelude and the policy steps do (FlightSqlRouter.nameDefaults).
      val refsConfigFor: ai.starlake.quack.model.PoolKey => ai.starlake.acl.model.Config = key =>
        val (db, schema) = ai.starlake.quack.edge.FlightSqlRouter.nameDefaults(sup.get(key))
        ai.starlake.acl.model.Config.forDuckDB(db, schema, attachedCatalogsOf(key))
      val routingInstruments =
        new ai.starlake.quack.observability.metrics.RoutingInstruments(metricsReg.composite)
      val routingRefsCache = new ai.starlake.quack.route.RoutingRefsCache()

      // Shared by the FlightSQL router and the native Quack front door (SessionOpened events).
      val routerEvents: ai.starlake.quack.spi.ManagerEventSink = {
        val sweepsFed = List(
          Option.when(mgrCfg.autoscale.enabled)(poolLoadStats.sink),
          Option.when(mgrCfg.hibernation.enabled)(poolActivity.sink)
        ).flatten
        if sweepsFed.isEmpty then moduleEventBus.sink
        else ai.starlake.quack.spi.ManagerEventSink.fanout((sweepsFed :+ moduleEventBus.sink)*)
      }

      // The snapshots running distributed queries read, kept from expiry.
      val splitPins =
        new ai.starlake.quack.ondemand.state.PostgresSplitPinStore(() =>
          store.jdbcDataSource.getConnection
        )

      // The distributed-query decision: this replica's shape statistics, loaded from statement
      // history while the kill switch is on and decisions learn, and the decider every door's
      // statements ask.
      val shapeStats = new ai.starlake.quack.split.ShapeStats(learning = mgrCfg.split.learn)
      if mgrCfg.split.enabled && mgrCfg.split.learn && telemetryStore.enabled then
        try
          shapeStats.load(
            telemetryStore.recentMeasuredRuns(
              ai.starlake.quack.split.ShapeStats.RunsPerShape,
              ai.starlake.quack.split.ShapeStats.BootRows
            )
          )
        catch
          case scala.util.control.NonFatal(e) =>
            System.err.println(
              s"WARN: split: shape statistics not loaded from statement history " +
                s"(${e.getClass.getSimpleName}); rates start from QOD_SPLIT_DEFAULT_SEC_PER_GIB"
            )
      // One caller registry and one set of meters for the decision and the run: a caller's
      // distributed query is gated once, and its decision and run count under the same labels.
      val splitCallers     = new ai.starlake.quack.split.SplitCallers
      val splitInstruments =
        new ai.starlake.quack.observability.metrics.SplitInstruments(metricsReg.composite)
      // A node's exchange address (its host and the backend's exchange port), None for a node that
      // serves no exchange: a pool holding such a node runs every statement on one node
      // (`no_exchange`). The exchange throughput each pool's producer tasks reached, which the
      // decision's cost model reads and the run teaches, in this replica's memory.
      val exchangeAddress: RunningNode => Option[String] = n =>
        backend.exchangePort(n).map(p => ai.starlake.quack.split.engine.RunNode.address(n.host, p))
      val exchangeRates =
        new ai.starlake.quack.split.engine.ExchangeRates(learning = mgrCfg.split.learn)
      val splitDecider = new ai.starlake.quack.split.SplitDecider(
        cfg = mgrCfg.split,
        engine = mgrCfg.engine,
        settingsOf = sup.splitSettings,
        catalogOf = key => Some(catalogReaders.splitCatalog(key.tenant, key.tenantDb)),
        planning = adapter.factsCall,
        keyRanges = adapter.systemRows,
        exchangeAddress = exchangeAddress,
        rates = exchangeRates,
        stats = shapeStats,
        callers = splitCallers,
        instruments = splitInstruments
      )
      // The engine's run: the writer, the exchange opens and closes as the system principal, each
      // stage task as the caller under its stage directive over the manager's own cancelable Quack
      // links (HTTP/1.1 only, as the front door's), the final stage through the door, and the
      // snapshot pinned in the control plane while the stages run. Every handle signs the
      // statement's start set (decision 20), so the run makes no policy check of its own. Building
      // it opens no connection, starts no fiber or thread and takes no slot: its HttpClient, whose
      // selector is a thread, is built at the first request of the first run. With split off
      // nothing here runs.
      val splitRunner = new ai.starlake.quack.split.engine.EngineRunner(
        split = mgrCfg.split,
        engine = mgrCfg.engine,
        nodes = new ai.starlake.quack.edge.quack.QuackEngineNodes(
          tracker = tracker,
          authorizer = (n, p) => adapter.authorizer(n, p),
          systemRows = adapter.systemRows,
          transport = ai.starlake.quack.edge.adapter.QuackTransport.deferred(
            new ai.starlake.quack.edge.adapter.QuackProtocol.JdkHttpTransport(
              java.net.http.HttpClient
                .newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(
                  java.time.Duration.ofNanos(
                    ai.starlake.quack.edge.adapter.QuackProtocol.NodeConnectTimeout.toNanos
                  )
                )
                .build()
            )
          ),
          stillServes = n => sup.get(n.poolKey).exists(_.nodes.exists(_.sameProcessAs(n))),
          nodeLeaseSec = mgrCfg.nodeLeaseSec,
          allocator = arrowAllocator,
          failureLog = ai.starlake.quack.split.SplitDecider.FailureLog.run
        ),
        signer = ai.starlake.quack.split.engine.ExchangeSigner.of(nodeKeys),
        exchangeAddress = exchangeAddress,
        callers = splitCallers,
        pins = splitPins,
        feedback = new ai.starlake.quack.split.SplitFeedback(shapeStats, mgrCfg.split),
        rates = exchangeRates,
        instruments =
          new ai.starlake.quack.observability.metrics.EngineInstruments(metricsReg.composite),
        splitInstruments = splitInstruments
      )
      val fsRouter = new FlightSqlRouter(
        sup,
        sessions,
        tracker,
        adapter,
        stmtHistory,
        stmtInstruments,
        classifier,
        activeStatements,
        eventJournal,
        stampWrites = mgrCfg.stampWrites,
        attachedCatalogsOf = attachedCatalogsOf,
        // The in-process sinks go FIRST: fanout has no error isolation, so a module
        // sink that throws must not be able to starve the autoscale demand signal or
        // the hibernation activity signal. Invariant: each of poolLoadStats.sink and
        // poolActivity.sink is ONLY wired when its sweep runs, because that sweep is
        // its sole drainer -- feeding either with its sweep disabled would grow the
        // in-memory map without bound.
        events = routerEvents,
        resumeHoldTimeout =
          scala.concurrent.duration.DurationLong(edgeCfg.resumeHoldTimeoutSec).seconds,
        routingRefs = routingRefsCache,
        refsConfigFor = refsConfigFor,
        locality = localityTracker,
        routingInstruments = routingInstruments,
        placement = placementDirectory,
        cacheAwareRouting = mgrCfg.routing.cacheAware,
        loadCapFactor = mgrCfg.routing.loadCapFactor,
        // Always mounted (Phase D decision 31): a tenant user's listings are narrowed to the
        // granted objects, and nothing switches that off.
        metadataFilterRewriter =
          new ai.starlake.quack.edge.meta.MetadataFilterRewriter(enabled = true),
        protectedWriteGuard = protectedWriteGuard,
        adminExecutor = adminExecutor,
        splitDecisions = splitDecider,
        splitRunner = splitRunner
      )
      // The OPA dry run reaches a node through the router (decision 25), so its handler is built
      // after it, sharing the one authorizer and the decision endpoint's dry-run results.
      val tenants = new TenantHandlers(
        sup,
        tenantDeleteEnabled = mgrCfg.tenantDeleteEnabled,
        onAuthChanged = tenantOidcRegistry.invalidate,
        audit = auditRecorder,
        opa = Some(opaAuthorizer),
        opaCfg = opaCfg,
        nodeRun = Some(OpaDryRun.nodeRun(fsRouter, dryRunResults))
      )

      // The try/catch downgrades JVM Errors (e.g. Arrow/Netty LinkageError) into a
      // RuntimeException: IO.attempt routes that, but treats raw Errors as fatal.
      // Handshake collaborators shared by the FlightSQL edge and the native Quack front door.
      val lookupPoolForEdge: (String, String) => Either[String, String] = (tenant, pool) =>
        sup.findPoolKeyByTenantAndPoolName(tenant, pool) match
          case None      => Left(s"pool '$pool' not found in tenant '$tenant'")
          case Some(key) =>
            // Tenant kill switch wins: a disabled tenant reports itself, not
            // its pool, to avoid leaking pool existence.
            sup.getTenant(key.tenant) match
              case Some(t) if t.disabled =>
                Left(s"tenant '${key.tenant}' is disabled")
              case _ =>
                sup.get(key) match
                  case Some(s) if s.disabled =>
                    Left(s"pool '${key.pool}' in tenant '${key.tenant}' is disabled")
                  case _ =>
                    Right(key.tenantDb)
      // The FlightSQL `tenant` param is the tenant id (case-insensitive).
      val resolveTenantForEdge: String => Option[ai.starlake.quack.model.Tenant] = raw =>
        sup.getTenant(raw)
      // Handshake authorize; Denied bubbles up as PERMISSION_DENIED, Unavailable (the tenant's
      // OPA unreachable) as UNAVAILABLE.
      val authorizeForEdge: ai.starlake.quack.ondemand.rbac.AuthzRequest => Either[
        ai.starlake.quack.ondemand.rbac.HandshakeDenial,
        ai.starlake.quack.ondemand.rbac.AuthorizedHandshake
      ] = sup.authorizeHandshakeDetailed

      // Branch targeting seam for the edge (Epic 1). The branch service is built later in this
      // block (it needs the preview executor); the edge only consults the holder at handshake
      // time, long after boot has bound it.
      var branchLookup
          : (String, String, String) => Either[String, ai.starlake.quack.model.PoolKey] =
        (_, _, b) => Left(s"branch '$b' not found (branching not yet wired)")
      // Refused FlightSQL and native Quack handshakes (issue #202), when the operator asks for them
      // (QOD_AUDIT_HANDSHAKE_FAILURES): one writer for both front doors, on the journal's queue, so
      // a row reaches the stdout sink as every journaled one does.
      val handshakeAudit =
        if mgrCfg.telemetry.auditHandshakeFailures then
          ai.starlake.quack.ondemand.telemetry.HandshakeAudit.toJournal(eventJournal)
        else ai.starlake.quack.ondemand.telemetry.HandshakeAudit.noop
      val edgeIO: IO[FlightEdgeServer] = IO.delay {
        try
          val srv = new FlightEdgeServer(
            EdgeConfig(
              edgeCfg.host,
              edgeCfg.port,
              edgeCfg.tlsEnabled,
              edgeCfg.tlsCertChain,
              edgeCfg.tlsPrivateKey,
              edgeCfg.sessionTtlSec,
              edgeCfg.maxInboundMessageBytes,
              edgeCfg.maxHeaderBytes,
              maxAnonymousCalls = edgeCfg.maxAnonymousCalls,
              flightThreads = edgeCfg.flightThreads,
              maxUnauthenticatedConnections = edgeCfg.maxUnauthenticatedConnections
            ),
            fsRouter,
            authService,
            lookupPoolForEdge,
            resolveTenantForEdge,
            authorizeForEdge,
            // The supervisor's policy versions: a session's grants follow them (SessionGrants).
            sup.policyVersions,
            sessionTokens.lookupResult,
            // Refused handshakes, as auth.login.failure (issue #202).
            handshakeAudit,
            // Branch targeting (Epic 1): the `branch` connection header.
            lookupBranch = (tenant, parentDb, branch) => branchLookup(tenant, parentDb, branch),
            patOf = patAuthenticator.resolve
          )
          srv.start()
          srv
        catch
          case t: Throwable =>
            throw new RuntimeException(s"FlightSQL edge init failed: ${t.getMessage}", t)
      }

      // Native Quack protocol front door: same handshake collaborators and router as the Flight
      // edge, its own listener. Built here, started right after the edge below.
      val quackDoor: Option[ai.starlake.quack.edge.quack.QuackFrontDoorServer] =
        Option.when(quackCfgResolved.enabled) {
          val handshake = new ai.starlake.quack.edge.EdgeHandshake(
            authService,
            lookupPoolForEdge,
            resolveTenantForEdge,
            authorizeForEdge,
            sup.policyVersions,
            sessionTokens.lookupResult,
            handshakeAudit,
            edge = "quack"
          )
          val quackSessions = new ai.starlake.quack.edge.quack.QuackSessionRegistry(
            sessionTtlSec = edgeCfg.sessionTtlSec,
            maxHeartbeatSec = quackCfgResolved.maxHeartbeatTimeoutSec
          )
          // HTTP/1.1 only: the JDK offers `Upgrade: h2c` on every http:// request, and its HTTP/2
          // reader queues inbound frames with no bound (see BoundedHttp). A node is ours, but the
          // client costs nothing to keep to what the node speaks.
          val transport = new ai.starlake.quack.edge.adapter.QuackProtocol.JdkHttpTransport(
            java.net.http.HttpClient
              .newBuilder()
              .version(java.net.http.HttpClient.Version.HTTP_1_1)
              .connectTimeout(
                java.time.Duration.ofNanos(
                  ai.starlake.quack.edge.adapter.QuackProtocol.NodeConnectTimeout.toNanos
                )
              )
              .build()
          )
          val door = new ai.starlake.quack.edge.quack.QuackFrontDoor(
            fsRouter,
            handshake,
            quackSessions,
            transport,
            routerEvents,
            Option(getClass.getPackage.getImplementationVersion).getOrElse("dev")
          )
          new ai.starlake.quack.edge.quack.QuackFrontDoorServer(
            quackCfgResolved,
            door.handle(_, _),
            door.isLive,
            door.sweep,
            door.closeAll()
          )
        }
      // A front door bind failure aborts boot exactly like an edge init failure.
      val dataPlaneIO: IO[FlightEdgeServer] =
        edgeIO.flatTap(_ =>
          quackDoor.fold(IO.unit)(d =>
            d.start().adaptError { case t =>
              new RuntimeException(s"Quack front door init failed: ${t.getMessage}", t)
            }
          )
        )

      val userHandlers =
        new UserHandlers(sup, userStore, audit = auditRecorder, sessionOf = bearerSessionOf)
      val roleHandlers       = new RoleHandlers(sup, userHandlers, audit = auditRecorder)
      val groupHandlers      = new GroupHandlers(sup, userHandlers, audit = auditRecorder)
      val membershipHandlers = new MembershipHandlers(sup, userHandlers, audit = auditRecorder)
      val poolPermHandlers   = new PoolPermissionHandlers(sup, userHandlers, audit = auditRecorder)
      val platformHandlers   = new PlatformHandlers(sup, userHandlers, audit = auditRecorder)
      val columnPolicyHandlers =
        new ai.starlake.quack.ondemand.api.RoleColumnPolicyHandlers(sup, audit = auditRecorder)
      val rowPolicyHandlers =
        new ai.starlake.quack.ondemand.api.RoleRowPolicyHandlers(sup, audit = auditRecorder)

      // Config page registry; values render with env-var substitutions applied.
      val liveConfig    = com.typesafe.config.ConfigFactory.load()
      val configEntries = ConfigRegistry.collect(
        ConfigRegistry.rootsFor(
          managerCls = classOf[ManagerConfig],
          flightCls = classOf[FlightConfig],
          authCls = classOf[AuthenticationConfig],
          validationCls = classOf[ai.starlake.quack.edge.config.ValidationConfig],
          metricsCls = classOf[MetricsConfig]
        )
      )
      val serverConfigHandlers =
        new ConfigHandlers(liveConfig, configEntries, telemetryStore.enabled)

      // The superuser-only security audit. It reads the configuration this replica booted with
      // (the live one with what the boot resolved laid over it: the embedded or demo control
      // plane, its passwords, the demo's TLS and binds) and the control plane on each request, so
      // it reports how this replica stands now. `dataPathOf` resolves the row itself: a lookup by
      // name would fall back to the default metastore for a row missing from the cache.
      val securityAuditHandlers =
        val auditConfig = ai.starlake.quack.ondemand.security.AuditConfig
          .resolved(
            liveConfig,
            mgrCfg,
            edgeCfg,
            quackCfgResolved,
            authCfg,
            ai.starlake.quack.ondemand.security.AuditConfig
              .trustAuthControlPlane(mgrCfg, demoControlPlane)
          )
        // The row facts read the supervisor's cached rows, as `dataPathOf` does: no full read of
        // the store per request.
        val facts = ai.starlake.quack.ondemand.security.LiveAuditFacts(
          store.jdbcDataSource,
          tenants = () => sup.listTenants(),
          tenantDbs = () => sup.listAllTenantDbs(),
          pools = () => sup.listAllPoolRows(),
          sup.dataPathOf,
          t =>
            mgmtAuth.authModeResolver.modeFor(Some(t)) ==
              Right(ai.starlake.quack.ondemand.auth.ManagementAuthMode.Oidc)
        )
        val replica =
          scala.util.Try(java.net.InetAddress.getLocalHost.getHostName).getOrElse("unknown")
        val version = Option(getClass.getPackage.getImplementationVersion).getOrElse("dev")
        new SecurityAuditHandlers(
          IO.defer(
            ai.starlake.quack.ondemand.security
              .SecurityAudit(
                ai.starlake.quack.ondemand.security.checks.SecurityChecks.all,
                ai.starlake.quack.ondemand.security.AuditContext(auditConfig, facts),
                replica,
                version
              )
              .run()
          )
        )

      val federatedSourceHandlers: Option[ai.starlake.quack.ondemand.api.FederatedSourceHandlers] =
        val dm               = mgrCfg.defaultMetastore
        val jdbcUrlForFed    = PgJdbcUrl.build(dm.pgHost, dm.pgPort, dm.dbName, tls = pgTls)
        val fedHandlersStore = new FederatedSourceStore(jdbcUrlForFed, dm.pgUser, dm.pgPassword)
        val resolver: (String, String) => Option[String] = (tenantName, tenantDbName) =>
          sup.listTenantDbsByTenant(tenantName).find(_.name == tenantDbName).map(_.id)
        val tenantIdResolver: String => Option[String] = tenantName =>
          sup.getTenant(tenantName).map(_.id)
        // Mirrors attachedCatalogsOf's dbName resolution: the tenant-db's own DuckDB catalog
        // alias, reserved so a new iceberg_rest source cannot be aliased onto it.
        val catalogAliasOf: String => Option[String] = tenantDbId =>
          sup.getTenantDbById(tenantDbId).map { td =>
            TenantDb.catalogAlias(sup.effectiveMetastoreFor(td.tenantId, td.name), td.name)
          }
        // Aggregated across the tenant-db's pool(s): a tenant-db id resolves to zero or more live
        // PoolStates, whose nodes' incarnations are looked up in the same AttachStatusRegistry the
        // node endpoint reads (attachFailuresOf above). This is the one guarded lookup on the
        // attach-reporting path, because unlike the handler-side calls it does real work
        // (supervisor map reads plus a scan) -- and it LOGS rather than swallowing, so a lookup
        // that starts throwing cannot masquerade as a healthy catalog in silence. Both supervisor
        // calls are plain in-memory map reads, so the per-source re-derivation costs a filter over
        // the pool map; hoisting it would mean reshaping the handler's parameter, which is not
        // worth it at this cost.
        val attachStatusOf: (String, String) => Option[String] = (tenantDbId, alias) =>
          scala.util.Try {
            sup.getTenantDbById(tenantDbId) match
              case None     => None
              case Some(td) =>
                val nodeIds = sup
                  .list()
                  .filter(st => st.key.tenant == td.tenantId && st.key.tenantDb == td.name)
                  .flatMap(_.nodes.map(_.nodeId))
                  .toSet
                attachRegistry.aliasSummary(alias, nodeIds)
          } match
            case scala.util.Success(v) => v
            case scala.util.Failure(t) =>
              logger.warn(
                s"attach status lookup failed for tenant-db $tenantDbId alias '$alias': " +
                  t.getMessage
              )
              None
        Some(
          new ai.starlake.quack.ondemand.api.FederatedSourceHandlers(
            fedHandlersStore,
            resolver,
            tenantIdResolver,
            audit = auditRecorder,
            scopeOf = credentialScopes.scopeOf,
            catalogAliasOf = catalogAliasOf,
            invalidateSources = federatedSourceCaches.sourcesChanged,
            publish = publisher,
            attachStatusOf = attachStatusOf
          )
        )

      val manifestHandlers = new ai.starlake.quack.ondemand.api.ManifestHandlers(
        store = store,
        supervisor = sup,
        managerVersion = "dev",
        hostname =
          scala.util.Try(java.net.InetAddress.getLocalHost.getHostName).getOrElse("unknown"),
        federatedStore = manifestFedStore,
        audit = auditRecorder,
        requireEncryption = mgrCfg.requireEncryption,
        tenantFilesRoot = mgrCfg.tenantFiles.rootOpt
      )

      // The routed executor (see boot.RoutedExecutor): restriction checks, EffectiveSet
      // resolution and attenuation, then FlightSqlRouter.execute with adminDispatch = false (the
      // SQL admin dialect's authorization does not know about PAT attenuation).
      def routedExecutor(
          recordExecution: Boolean
      ): ai.starlake.quack.ondemand.api.CatalogPreviewHandlers.PreviewExecutor =
        ai.starlake.quack.boot.RoutedExecutor(
          sup,
          classifier,
          ai.starlake.quack.boot.RoutedExecutor.viaRouter(fsRouter)
        )(recordExecution)

      val previewExecutor: ai.starlake.quack.ondemand.api.CatalogPreviewHandlers.PreviewExecutor =
        routedExecutor(recordExecution = false)

      // Node-held catalog reads run as the manager's system caller (see RoutedNodeCatalog): the
      // REST gate has scoped the caller, and the DuckLake browser reads grants-blind too.
      nodeCatalogQuery.set { (key, sql) =>
        previewExecutor(
          ExecCaller.system(s"catalog-${key.tenant}-${key.tenantDb}"),
          key,
          sql
        ).flatMap {
          case Left(failure) => IO.pure(Left(failure))
          case Right(result) =>
            IO.blocking(ArrowRowsDecoder.decode(result.rows, 100000)._2)
              .guarantee(IO(result.close()))
              .map(Right(_))
        }
      }

      // SPI contract: moduleStart runs m.start(ctx) for every module BEFORE the
      // ManagerServer is constructed, so routes built inside start() are honored. One context per
      // module: its systemSql is bound to that module's name (the label and audit actor of every
      // statement it runs), so a module cannot act under another's. Built here, after the routed
      // executor it runs on; recordExecution = true, so its statements reach statement history,
      // the write audit and the DuckLake commit author like any other write.
      def moduleCtxFor(
          m: ai.starlake.quack.spi.ManagerModule
      ): ai.starlake.quack.spi.ManagerContext =
        ai.starlake.quack.spi.ManagerContext(
          supervisor = sup,
          users = userStore,
          controlPlaneDs = store.jdbcDataSource,
          rawConfig = com.typesafe.config.ConfigFactory.load(),
          audit = auditRecorder,
          singleton = singletonTasks,
          // Total like the REST handlers' resolver, and PAT-aware like it: no credential, or one
          // that does not resolve, is SessionScope.NoAccess to a module gate.
          scopeOf = credentialScopes.scopeOf,
          sessionOf = jwtSessionOf,
          platformCallerOf = credentialScopes.platformCallerOf,
          systemSql = ai.starlake.quack.ondemand.module
            .ModuleSystemSql(m.name, routedExecutor(recordExecution = true), auditRecorder),
          // The stored sources of this module's own types, through the store the federation
          // handlers write.
          ownSources = manifestFedStore.fold[ai.starlake.quack.spi.OwnSources](
            ai.starlake.quack.ondemand.module.ModuleOwnSources.Empty
          )(fs => ai.starlake.quack.ondemand.module.ModuleOwnSources.of(m, fs))
        )
      val moduleStart: IO[Unit] =
        modules.traverse_(m =>
          IO(logger.info(s"module ${m.name}: starting")) *> m.start(moduleCtxFor(m))
        )

      // REST data edge (quack-data-edge): a PAT bearer, or a JWT of the path tenant's own OIDC
      // provider, every request one SELECT through the SAME routed executor MCP run_sql uses. The
      // data statement runs with recordExecution = true, so statement history and metering see it
      // like any other door; the schema probe runs unrecorded, like FlightSQL's prepare-time probe,
      // and is recorded only when refused. Served under /data/ on the manager's own listener,
      // mounted ahead of the manager's routes.
      val restEdge: Option[ai.starlake.quack.edge.rest.RestEdgeRoutes] =
        Option.when(restCfgResolved.enabled) {
          // What /rows pages may hold of the heap at once. A body the server never pulls (a
          // connection broken before its response was written) gives its share back 120 s after
          // it was encoded: Ember starts writing a response as soon as it has it, and the
          // backstop stops once the writing begins, so the hold only has to outlast that gap,
          // with ample room for a manager under load.
          val pageBudget = ai.starlake.quack.edge.rest.RestPageBudget.forHeap(
            restCfgResolved.maxResponseBytes,
            Runtime.getRuntime.maxMemory,
            unpulledHold = scala.concurrent.duration.FiniteDuration(
              120L,
              java.util.concurrent.TimeUnit.SECONDS
            )
          )
          // The edge's meters (qod_data_edge_*), on the same composite as the authorization and
          // OPA meters, shared by the handlers (a route's answers) and the routes (the rest).
          val restMetrics =
            new ai.starlake.quack.observability.metrics.RestEdgeInstruments(metricsReg.composite)
          // ONE failed-auth throttle, shared by the routes' pre-route check and the handlers that
          // record failures; each new block is audited (auth.rest.throttled), at most one row a
          // second whatever the number of client keys blocked.
          val throttle = ai.starlake.quack.edge.rest.AuthThrottle(
            restCfgResolved,
            ai.starlake.quack.edge.rest.AuthThrottle.auditingBlocks(
              auditRecorder,
              new ai.starlake.quack.ondemand.telemetry.AuditRateLimiter(intervalMillis = 1000)
            )
          )
          val handlers = new ai.starlake.quack.edge.rest.RestEdgeHandlers(
            restCfgResolved,
            sup,
            patAuthenticator.resolve,
            routedExecutor(recordExecution = true),
            previewExecutor,
            catalogReader,
            (tenant, tenantDb, tag) =>
              store.findSnapshotTag(tenant, tenantDb, tag).map(_.snapshotId),
            // The probe runs unrecorded; a refused one is recorded once, as FlightSQL's (#211).
            recordRefusedProbe = (caller, key, sql, failure) =>
              fsRouter.recordRefusedProbe(
                caller.identity,
                key,
                sql,
                None,
                failure,
                source = caller.source,
                patId = caller.patId
              ),
            pageBudget = pageBudget,
            // Bearer JWTs: the path tenant's OWN provider only, never the manager-wide chain, and
            // only for a registered tenant, checked before the registry is asked.
            resolveOidc = new ai.starlake.quack.edge.rest.RestOidc(
              tenantId = t => sup.getTenant(t).map(_.id),
              providerFor = tenantOidcRegistry.forTenant,
              findUser = (t, u) => sup.findUserForLogin(t, u),
              // A disabled tenant's tokens are refused like a PAT of its users (PatAuthenticator).
              tenantDisabled = sup.tenantDisabled,
              maxVerificationsPerTenant = restCfgResolved.oidcVerificationsPerTenant
            ).resolve,
            metrics = restMetrics,
            throttle = Some(throttle),
            // One in-flight slot per request, held until its node work ends:
            // maxConcurrentPerUser per principal, maxConcurrentRequests for the edge.
            limiter = Some(ai.starlake.quack.edge.rest.UserLimiter(restCfgResolved))
          )
          new ai.starlake.quack.edge.rest.RestEdgeRoutes(
            restCfgResolved,
            ai.starlake.quack.edge.rest.RestEdgeRoutes.serverEndpoints(handlers),
            pageBudget = pageBudget,
            metrics = restMetrics,
            throttle = Some(throttle)
          )
        }

      // The executor identity of the catalog preview / data-diff / undrop / restore handlers:
      // session -> its user, PAT -> its owner WITH its restriction and id, anything else (no
      // credential included) -> 401. Never a system caller: that is the manager's own work.
      val restCaller = ai.starlake.quack.ondemand.api.RestCaller(
        sessionOf = jwtSessionOf,
        patOf = patAuthenticator.resolve
      )

      // Self-service surface for non-admin sessions; scopes strictly to the
      // session's own (tenant, username), so it takes no tenant/user input. Built after
      // restCaller: the pool listing resolves its caller exactly as the executor-identity
      // handlers above do.
      val profileHandlers = new ai.starlake.quack.ondemand.api.ProfileHandlers(
        // Composed bearer lookup, session JWT first then PAT: a PAT owner sees the
        // same self-scoped profile a login session would.
        bearerSessionOf,
        telemetryStore,
        id => sup.getTenantById(id),
        sup,
        restCaller,
        // The table counts the database list shows, for the databases a member may connect to.
        tableCountOf = tenantDbs.tableCountFor
      )
      // Users' own S3 credentials (decision 23): self-service on the profile routes, an admin's
      // list and remove on the user routes. The data-folder check reads the live deny set.
      val s3CredentialHandlers = new ai.starlake.quack.ondemand.api.UserS3CredentialHandlers(
        sup,
        restCaller,
        mgrCfg.userS3.endpoints,
        locationRules.dataFolderOverlap,
        auditRecorder
      )
      // The node-to-manager credentials fetch (POST /api/internal/authz/credentials), served by the
      // node verdict listener, not the REST port; it answers only handles this replica minted
      // (issuedHandles).
      val credentialsRoute =
        new ai.starlake.quack.edge.authz.CredentialsRoute(nodeKeys, issuedHandles, servedUserS3)

      val previewHandlers: Option[ai.starlake.quack.ondemand.api.CatalogPreviewHandlers] = Some(
        new ai.starlake.quack.ondemand.api.CatalogPreviewHandlers(
          sup,
          store,
          restCaller,
          previewExecutor,
          catalogReader,
          mgrCfg.catalog,
          catalogAlias = (t, td) => TenantDb.catalogAlias(sup.effectiveMetastoreFor(t, td), td),
          audit = auditRecorder
        )
      )

      // Iceberg catalog views: metadata statements run privileged on an attached read node
      // (NodeMetadataQuery); preview and diff data go through the routed executor as the caller.
      // `isAttached` keys on node.startedAt.toEpochMilli, the same incarnation key
      // IcebergAttachVerifier records with, or the lookup never matches.
      val icebergCatalogHandlers: Option[ai.starlake.quack.ondemand.api.IcebergCatalogHandlers] =
        manifestFedStore.map { fedStore =>
          val meta = new ai.starlake.quack.ondemand.catalog.iceberg.NodeMetadataQuery(
            readPool = (t, td) => ai.starlake.quack.ondemand.api.PoolPicks.readPoolKey(sup, t, td),
            readNodes = key =>
              sup
                .snapshot(key)
                .toList
                .flatMap(_.nodes)
                .filter(n =>
                  n.role == ai.starlake.quack.model.Role.ReadOnly ||
                    n.role == ai.starlake.quack.model.Role.Dual
                ),
            isAttached =
              (n, alias) => attachRegistry.isAttached(n.nodeId, n.startedAt.toEpochMilli, alias),
            attachSummary = (alias, ids) => attachRegistry.aliasSummary(alias, ids),
            send = (n, sql) =>
              adapter.send(
                n,
                sql,
                ai.starlake.quack.edge.authz.NodePrincipal.System,
                session = None,
                recordLoad = false
              ),
            timeoutSec = mgrCfg.catalog.previewTimeoutSec,
            maxRows = 10000
          )
          new ai.starlake.quack.ondemand.api.IcebergCatalogHandlers(
            sup,
            sourcesOf = tdId => fedStore.listEnabledSources(tdId),
            meta = meta,
            executor = previewExecutor,
            callerOf = restCaller,
            cfg = mgrCfg.catalog,
            audit = auditRecorder
          )
        }

      val undropHandlers: Option[ai.starlake.quack.ondemand.api.CatalogUndropHandlers] = Some(
        new ai.starlake.quack.ondemand.api.CatalogUndropHandlers(
          sup,
          routedExecutor(recordExecution = true),
          catalogReader,
          mgrCfg.catalog,
          restCaller,
          audit = auditRecorder,
          // UNDROP TABLE's CTAS, as the session itself: its own effective set, claims included.
          sessionExecutor = (connectionId, user, poolKey, sql, eff, commitMessage) =>
            fsRouter.executeOneShot(
              connectionId,
              user,
              poolKey,
              sql,
              eff,
              commitMessage = Some(commitMessage)
            )
        )
      )
      undropHandlers.foreach(h => undropStatement.set(h.undropStatement))

      val postgresMergeFence = new ai.starlake.quack.ondemand.branch.PostgresMergeFence(pgTls)
      val restoreHandlers: Option[ai.starlake.quack.ondemand.api.CatalogRestoreHandlers] = Some(
        new ai.starlake.quack.ondemand.api.CatalogRestoreHandlers(
          sup,
          store,
          routedExecutor(recordExecution = false),
          routedExecutor(recordExecution = true),
          catalogReader,
          mgrCfg.catalog,
          restCaller,
          fence = postgresMergeFence,
          catalogAlias = (t, td) => TenantDb.catalogAlias(sup.effectiveMetastoreFor(t, td), td),
          audit = auditRecorder
        )
      )

      // Branches (Epic 1): the lifecycle service and its REST handlers. Their gate accepts a session
      // JWT (UI / CLI login) or a PAT (the MCP data tools curry the bearer as apiKey); no credential,
      // or any other token, is refused with 401.
      lazy val branchService: ai.starlake.quack.ondemand.branch.BranchService =
        new ai.starlake.quack.ondemand.branch.BranchService(
          cfg = mgrCfg.branching,
          sup = sup,
          store = store,
          resolveReader = catalogReader,
          cloneCatalog = (meta, parentDb, branchDb, path) =>
            ai.starlake.quack.ondemand.branch
              .BranchCloner(meta, tls = pgTls)
              .clone(parentDb, branchDb, path),
          mergeExecutor = ai.starlake.quack.boot.BranchWiring
            .mergeExecutor(mgrCfg.branching, ephemeralBackend, adapter),
          mergeFence = postgresMergeFence,
          counter = ai.starlake.quack.boot.BranchWiring.changeCounter(
            previewExecutor,
            b => branchService.poolKeyOf(b),
            scala.concurrent.duration.DurationInt(mgrCfg.catalog.previewTimeoutSec).seconds
          ),
          purgeFiles = ai.starlake.quack.boot.BranchWiring.purgeFiles,
          audit = auditRecorder,
          events = moduleEventBus.sink
        )
      branchLookup = (tenant, parentDb, branch) =>
        branchService
          .resolveTarget(tenant.toLowerCase(Locale.ROOT), parentDb, branch)
          .left
          .map(_.message)
          .map(_._2)
      val branchHandlers: Option[ai.starlake.quack.ondemand.api.BranchHandlers] =
        previewHandlers.map { ph =>
          new ai.starlake.quack.ondemand.api.BranchHandlers(
            sup,
            branchService,
            ph,
            callerOf = restCaller,
            audit = auditRecorder
          )
        }

      // MCP endpoint (POST /mcp): the agent-facing tool surface over the SAME handler
      // instances REST uses. Auth is a PAT only; the run_sql path goes through
      // routedExecutor(recordExecution = true) so DuckLake snapshots carry the acting
      // user's author stamp exactly like FlightSQL writes.
      val mcpRoutes: Option[org.http4s.HttpRoutes[IO]] =
        if !mgrCfg.mcp.enabled then None
        else
          val mcpScopeOf: ai.starlake.quack.ondemand.auth.SessionScope.Resolver =
            credentialScopes.scopeOf
          for
            cat      <- catalogHandlers
            hist     <- catalogHistoryHandlers
            tagH     <- tagHandlers
            maint    <- maintenanceHandlers
            resto    <- restoreHandlers
            undropH2 <- undropHandlers
          yield
            val dataTools = new ai.starlake.quack.mcp.McpDataTools(
              mgrCfg.mcp,
              routedExecutor(recordExecution = true),
              sup,
              cat,
              hist,
              tagH,
              tenantDbs,
              profileHandlers,
              mcpScopeOf,
              branchTarget = (tenant, database, branch) =>
                branchService
                  .resolveTarget(tenant, database, branch)
                  .left
                  .map(_.message)
                  .map { case (b, key) => (b.tenantDbName, key) },
              iceberg = icebergCatalogHandlers,
              sampleTimeout =
                scala.concurrent.duration.DurationInt(mgrCfg.catalog.previewTimeoutSec).seconds
            )
            val branchTools =
              branchHandlers.map(bh => new ai.starlake.quack.mcp.McpBranchTools(bh, mcpScopeOf))
            val adminTools = new ai.starlake.quack.mcp.McpAdminTools(
              pools,
              nodes,
              activeStmtHandlers,
              maint,
              tagH,
              auditHandlers,
              tenantDbs,
              mcpScopeOf
            )
            val identityTools = new ai.starlake.quack.mcp.McpIdentityTools(
              tenants,
              userHandlers,
              groupHandlers,
              roleHandlers,
              membershipHandlers,
              mcpScopeOf,
              tenantLocationHandlers
            )
            val accessTools = new ai.starlake.quack.mcp.McpAccessTools(
              roleHandlers,
              columnPolicyHandlers,
              rowPolicyHandlers,
              poolPermHandlers,
              mcpScopeOf
            )
            val platformTools = new ai.starlake.quack.mcp.McpPlatformTools(
              resto,
              undropH2,
              federatedSourceHandlers,
              manifestHandlers,
              patHandlers,
              serverConfigHandlers,
              historyApiHandlers,
              usageHandlers,
              mcpScopeOf
            )
            new ai.starlake.quack.mcp.McpRoutes(
              mgrCfg.mcp,
              patAuthenticator.resolve,
              dataTools.tools ++ branchTools.toList.flatMap(_.tools) ++ adminTools.tools ++
                identityTools.tools ++ accessTools.tools ++ platformTools.tools ++
                new ai.starlake.quack.mcp.McpProfileTools(s3CredentialHandlers).tools,
              serverVersion = "dev",
              limits = mgrCfg.restLimits,
              textForTenant = TenantDb.textShownToTenant(_, sup.metastoreDefaults),
              managedBucketMask = sup.managedBucketMask
            ).routes
      if mgrCfg.mcp.enabled && mcpRoutes.isEmpty then
        logger.warn("mcp: enabled but a required handler is unwired; POST /mcp not mounted")
      else if mgrCfg.mcp.enabled then logger.info("mcp: serving POST /mcp (bearer auth: PAT)")
      else logger.info("mcp: disabled (QOD_MCP_ENABLED=false); POST /mcp not mounted")

      // The first path segments after `api` that core serves or reserves: no module with a
      // platform surface may take one as its name (ModuleSurfaces.validate).
      val coreApiSegments: Set[String] =
        ai.starlake.quack.ondemand.module.ModuleSurfaces.coreApiSegments
      // Reads the module surfaces (endpoints / publicPathPrefixes / staticMounts, and the
      // validated platform surfaces), so it MUST run after moduleStart; called from the IO chain
      // below.
      def buildManagerServer(
          surfaces: ai.starlake.quack.ondemand.module.ModuleSurfaces
      ): ManagerServer = new ManagerServer(
        mgrCfg,
        edgeCfg,
        pools,
        nodes,
        tenants,
        tenantDbs,
        health,
        authHandlers,
        sessionTokens,
        authService.hasProviders,
        historyHandlers,
        catalogHandlers,
        tagHandlers,
        maintenanceHandlers,
        previewHandlers,
        catalogHistoryHandlers,
        undropHandlers,
        restoreHandlers,
        metricsEndpoint,
        userHandlers,
        roleHandlers,
        groupHandlers,
        membershipHandlers,
        poolPermHandlers,
        serverConfigHandlers,
        manifestHandlers,
        federatedSourceHandlers,
        columnPolicyHandlers,
        rowPolicyHandlers,
        activeStmtHandlers,
        audit = auditRecorder,
        securityAudit = securityAuditHandlers,
        auditLimiter = new ai.starlake.quack.ondemand.telemetry.AuditRateLimiter(),
        auditHandlers = auditHandlers,
        history = historyApiHandlers,
        usage = usageHandlers,
        profile = profileHandlers,
        moduleEndpoints = modules.flatMap(_.endpoints),
        // As validated: ModuleSurfaces.validate read each module's getter once.
        modulePublicPrefixes = surfaces.publicPrefixes,
        moduleStaticMounts = modules.flatMap(_.staticMounts),
        moduleStaffPrefixes = surfaces.staffPrefixes,
        platform = Some(platformHandlers),
        consolePages = surfaces.pages,
        consoleLinks = surfaces.links,
        sourceTypes = surfaces.sourceTypes,
        passwordReset = Some(passwordResetHandlers),
        pat = Some(patHandlers),
        branches = branchHandlers,
        // Always mounted: outside fleet mode `fleetBackend` is None and every fleet route answers
        // 400 fleet_disabled (the UI and `qod fleet` key on it) instead of a bare 404.
        fleet = Some(
          new ai.starlake.quack.ondemand.api.FleetHandlers(
            store,
            mgrCfg.fleet,
            backend = fleetBackend,
            publish = publisher,
            audit = auditRecorder,
            nodeKeys = nodeKeys,
            nodeExtensions = mgrCfg.nodeExtensions,
            nodeFiles = mgrCfg.nodeFiles,
            nodeAuthzLimits = mgrCfg.nodeAuthzLimits,
            // The environment DuckLakeInitializer reads the manager's QOD_S3_* from.
            readEnv = sys.env.get
          )
        ),
        patAuth = Some(patAuthenticator),
        scim = Some(
          new ai.starlake.quack.ondemand.api.ScimHandlers(sup, userStore, auditRecorder)
        ),
        canonicalTenantIdOf = t =>
          ai.starlake.quack.ondemand.api.HandlerResolvers.resolveTenantId(sup, t),
        mcpRoutes = mcpRoutes,
        dataEdgeRoutes = restEdge.map(_.routes),
        quackCfg = Some(quackCfgResolved),
        icebergCatalog = icebergCatalogHandlers,
        tenantLocations = Some(tenantLocationHandlers),
        s3Credentials = Some(s3CredentialHandlers),
        staffPrincipal = sup.staffPrincipal
      )
      // Nodes' verdict and credential calls: a listener of their own, bound with REST.
      val nodeInternal = new ai.starlake.quack.edge.authz.NodeInternalServer(
        internalHost,
        internalPort,
        mgrCfg.nodeAuthz.internalMaxConnections,
        List(
          credentialsRoute.routes,
          decideRoute.routes,
          new ai.starlake.quack.edge.authz.PolicyRoute(nodeKeys).routes
        )
      )
      // One managed-object-store client for both the boot probe below and the purge
      // worker further down. Constructed unconditionally: the SDK client it wraps is
      // lazy, so nothing is touched while managed storage is off.
      val managedStoreClient =
        new ai.starlake.quack.ondemand.storage.S3ManagedStoreClient(mgrCfg.managedObjectStore)

      // Leader-only boot duties, in LeaderDuties' order: the bootstrap hook writes the store
      // BEFORE restore() so the supervisor cache reflects imported state and reconcile() can spawn
      // those pools (inverting leaves the REST/UI on an empty cache after boot); serve
      // provisioning creates through the supervisor AFTER it, before DuckLake init and reconcile.
      // The shared wiring builds one set of duties, selects the boot path, and starts the
      // coordinator, refresh and gated reconcile loops once the listeners are up.
      val haRuntime =
        val bootstrap = DemoBootstrapHook.run(
          env = k => sys.env.get(k).orElse(sys.props.get(k)),
          readFile = path =>
            if path.startsWith("classpath:") then
              val resource = path.stripPrefix("classpath:")
              scala.util.Try {
                val stream = Option(getClass.getClassLoader.getResourceAsStream(resource))
                  .getOrElse(
                    throw new java.io.FileNotFoundException(
                      s"classpath resource not found: $resource"
                    )
                  )
                scala.util.Using.resource(stream)(s =>
                  scala.io.Source.fromInputStream(s, "UTF-8").getLines().mkString("\n")
                )
              }
            else
              scala.util.Using(
                scala.io.Source.fromFile(path)(using scala.io.Codec.UTF8)
              )(_.getLines().mkString("\n"))
          ,
          store = store,
          fedStore = manifestFedStore,
          requireEncryption = mgrCfg.requireEncryption
        )
        haWiring.prepare(
          bootstrap = bootstrap,
          restoreMark = IO.delay(sup.restoreMark()),
          restore = mark => IO.blocking(sup.tryRestoreSince(mark)),
          provision = ServeProvisionHook.run(
            env = k => sys.env.get(k).orElse(sys.props.get(k)),
            sup = sup,
            tenants = tenants,
            tenantDbs = tenantDbs,
            pools = pools
          ),
          planDuckLakeInit = sup.planDuckLakeInit(),
          initDuckLake = inTerm => sup.runPlannedDuckLakeInit(inTerm),
          // Refills the K8s per-pod token cache from the qod-token-* Secrets, and on a fleet
          // releases claims a crashed manager left; no-op in local mode. Reconcile takes node
          // tokens from the store and does not depend on it (see LeaderDuties).
          discover = backend
            .discoverExisting()
            .flatMap(found =>
              IO.delay(logger.info(s"discovered ${found.size} pre-existing node(s)"))
            ),
          reconcile = sup.reconcile(),
          seedRevoked = IO.blocking(sessionTokens.seedRevoked(store.listRevokedJti())),
          restoreReplica = IO.blocking(sup.restore()),
          purgeExpiredRevoked = IO.blocking {
            store.purgeExpiredRevokedJti(java.time.Instant.now())
            ()
          },
          reconcileLoop = gate =>
            if mgrCfg.reconcileIntervalSec > 0 then
              logger.info(s"periodic reconcile every ${mgrCfg.reconcileIntervalSec}s")
              sup.reconcileLoop(
                scala.concurrent.duration.DurationInt(mgrCfg.reconcileIntervalSec).seconds,
                gate
              )
            else
              logger.info("periodic reconcile disabled (reconcileIntervalSec=0)")
              IO.unit
          ,
          refreshPeriod =
            scala.concurrent.duration.DurationInt(mgrCfg.ha.topologyRefreshSec).seconds
        )

      haRuntime.beforeServe *>
        // One-shot purge at boot: single-manager mode never runs the HA leader's
        // periodic purge of expired denylist rows.
        IO.delay(store.purgeExpiredRevokedJti(java.time.Instant.now())) *>
        IO.delay(warnOpaTenantsWithoutUrl()) *>
        // Row policies naming a column their table no longer has deny every statement reading
        // it: reported per policy, after restore() so catalog names resolve, in the background
        // (one catalog read per table), never delaying the boot.
        IO.blocking(
          ai.starlake.quack.edge.rls.StaleRowPolicyReport
            .report(store, sup, catalogReaders.get)
        ).handleError(e => logger.warn(s"stale row policy report: ${e.getClass.getSimpleName}"))
          .start *>
        // Column masks whose result does not have their column's type make the column unreadable
        // on qod-node: reported per policy, in the background, like the row policies above.
        IO.blocking(
          ai.starlake.quack.edge.cls.MaskTypeReport.report(store, sup, catalogReaders.get)
        ).handleError(e => logger.warn(s"mask type report: ${e.getClass.getSimpleName}"))
          .start *>
        // Managed object store reachability probe. Advisory only: an unreachable or
        // mis-credentialed bucket must never stop the manager from booting. It does
        // not gate managed tenant-db creates either - those still succeed at the
        // control plane; the failure only surfaces later, when a node tries to
        // ATTACH against the missing bucket.
        (if !mgrCfg.managedObjectStore.enabled then IO.unit
         else
           IO.blocking(managedStoreClient.ensureBucket()).attempt.map {
             case Right(Right(())) =>
               logger.info(
                 s"managed object store ready: bucket '${mgrCfg.managedObjectStore.bucket}'"
               )
             case Right(Left(err)) =>
               logger.warn(
                 s"managed object store unreachable: managed creates still succeed " +
                   s"at the control plane, but their nodes will fail to ATTACH until " +
                   s"the store recovers: $err"
               )
             case Left(t) =>
               logger.warn(
                 s"managed object store unreachable: managed creates still succeed " +
                   s"at the control plane, but their nodes will fail to ATTACH until " +
                   s"the store recovers: " +
                   Option(t.getMessage).getOrElse(t.toString)
               )
           }) *>
        moduleStart *>
        // Modules may build their MutationGates only inside start(), so this reads
        // them strictly after moduleStart and before the server binds. The IO.defer
        // is load-bearing: without it the modules.flatMap(_.mutationGates) argument
        // evaluates when this IO chain is CONSTRUCTED (before anything runs), captures
        // the pre-start empty list, and every gate silently never registers - live
        // enforcement off while module suites (which wire gates directly) stay green.
        IO.defer(sup.setMutationGates(modules.flatMap(_.mutationGates))) *>
        // The platform surfaces (issue #274) are read after start() too, so the same deferral
        // applies. A refused one aborts the boot before any listener binds.
        IO.defer(
          IO.fromEither(
            ai.starlake.quack.ondemand.module.ModuleSurfaces
              .validate(
                modules,
                coreApiSegments,
                wire =>
                  ai.starlake.quack.ondemand.federation.FederatedSourceProviders
                    .of(wire)
                    .isDefined
              )
              .left
              .map(msg => new IllegalStateException(s"module surfaces refused: $msg"))
          )
        ).flatMap { surfaces =>
          IO.delay(sup.setDeclaredPermissions(surfaces.permissions)) *>
            // Stderr, never the logger, whose default level is ERROR.
            IO.delay(
              ai.starlake.quack.ondemand.rbac.PlatformPermissionReport
                .lines(sup.listPlatformRoles(), surfaces.permissions.map(_.name).toSet)
                .foreach(System.err.println)
            ) *>
            IO.delay(buildManagerServer(surfaces))
        }.flatMap { mgr =>
          // The node listener first, then REST, released in the reverse order: one `use`.
          nodeInternal.resource.flatMap(_ => mgr.serve).use { _ =>
            logger.info(
              s"manager REST on ${mgrCfg.host}:${mgrCfg.port}, " +
                s"edge FlightSQL on ${edgeCfg.host}:${edgeCfg.port}"
            )
            dataPlaneIO.attempt.flatMap {
              case Right(edge) =>
                logger.info("edge FlightSQL started")
                quackDoor.foreach(_ => logger.info("Quack front door started"))
                restEdge.foreach(_ =>
                  logger.info("REST data edge: serving GET /data/v1 on the manager port (PAT)")
                )
                // Stdout banner (default log level is ERROR), once both listeners are up.
                println(
                  Banner.startup(
                    mgrCfg.defaultMetastore.asMap,
                    mgrCfg.host,
                    mgrCfg.port,
                    edgeCfg.host,
                    edgeCfg.port,
                    edgeCfg.tlsEnabled,
                    quack = quackDoor.map(_ =>
                      (quackCfgResolved.host, quackCfgResolved.port, quackCfgResolved.tlsEnabled)
                    ),
                    dataEdge = restEdge.isDefined,
                    aclMode = opaCfg.defaultMode,
                    opaTenants = sup.listTenants().count(_.acl.isOpa(opaCfg.defaultMode)),
                    cliConfigFile = sys.env.get("QOD_CONFIG_FILE").filter(_.nonEmpty),
                    problems = sup.startupProblems(),
                    pgTls = pgTls
                  )
                )
                val shutdownCoordinator = new ai.starlake.quack.boot.ShutdownCoordinator(
                  edge = edge,
                  backend = backend,
                  quackFrontDoor = quackDoor,
                  coordinator = coordinator,
                  eventJournal = eventJournal,
                  telemetryStore = telemetryStore,
                  store = store,
                  userStore = userStore,
                  patStore = patStore,
                  catalogReaders = catalogReaders,
                  tracker = tracker,
                  modules = modules,
                  moduleEventBus = moduleEventBus,
                  drainTimeoutSec = mgrCfg.drainTimeoutSec
                )
                shutdownCoordinator.installJvmHook()
                val gracefulShutdown: IO[Unit] = shutdownCoordinator.gracefulShutdown

                val maintenanceWiring = new ai.starlake.quack.boot.MaintenanceWiring(
                  store = store,
                  sup = sup,
                  backend = ephemeralBackend,
                  adapter = adapter,
                  poolLocks = poolLocks,
                  catalogReader = catalogReader,
                  maintenance = mgrCfg.maintenance,
                  livenessTimeoutSec = mgrCfg.maintenance.livenessTimeoutSec,
                  isLeader = () => coordinator.forall(_.isLeader),
                  haEnabled = mgrCfg.ha.enabled,
                  audit = auditRecorder,
                  metrics = new MaintenanceMetrics.Micrometer(metricsReg.composite),
                  splitPins = splitPins
                )
                val maintenanceSchedulerFiber = maintenanceWiring.schedulerFiber
                val maintenanceDrainFiber     = maintenanceWiring.drainFiber

                val autoscaleWiring = new ai.starlake.quack.boot.AutoscaleWiring(
                  cfg = mgrCfg.autoscale,
                  views = () =>
                    ai.starlake.quack.boot.AutoscaleWiringSupport
                      .views(sup, store, mgrCfg.autoscale),
                  flushLocal = () =>
                    poolLoadStats.drainClosed().foreach { case ((key, bucketMs), s) =>
                      sup
                        .poolId(key)
                        .foreach(id =>
                          store.addPoolLoad(
                            id,
                            java.time.Instant.ofEpochMilli(bucketMs),
                            s.statements,
                            s.totalDurationMs
                          )
                        )
                    },
                  purge =
                    () => store.purgePoolLoad(java.time.Instant.now().minusSeconds(3600)): Unit,
                  // Both directions are the same supervisor call: scale() takes the
                  // target size and the new distribution the decision core computed.
                  // force = false keeps the quota gate and the pool lock in play, so a
                  // rejected scale surfaces as a Left the wiring counts as a failure.
                  scale = { a =>
                    val (k, t, d) = a match
                      case ai.starlake.quack.ondemand.autoscale.AutoscaleAction
                            .ScaleOut(k, t, d) =>
                        (k, t, d)
                      case ai.starlake.quack.ondemand.autoscale.AutoscaleAction.ScaleIn(k, t, d) =>
                        (k, t, d)
                    sup
                      .scale(
                        k,
                        t,
                        d,
                        force = false,
                        reason = "autoscale",
                        onBusy = PoolSupervisor.OnBusy.Skip("autoscale")
                      )
                      .attempt
                      .flatMap {
                        // A pool another holder has (a drain): the wiring retries it next sweep.
                        case Left(busy: PoolSupervisor.PoolBusy) => IO.raiseError(busy)
                        case Right(_)                            => IO.pure(Right(()))
                        case Left(e) => IO.pure(Left(Option(e.getMessage).getOrElse(e.toString)))
                      }
                  },
                  isLeader = () => coordinator.forall(_.isLeader),
                  audit = auditRecorder
                )
                val autoscaleFiber = autoscaleWiring.fiber

                val hibernationWiring = new ai.starlake.quack.boot.HibernationWiring(
                  cfg = mgrCfg.hibernation,
                  views = () =>
                    ai.starlake.quack.boot.HibernationWiringSupport
                      .views(sup, mgrCfg.hibernation),
                  activityByKey =
                    () => ai.starlake.quack.boot.HibernationWiringSupport.activityByKey(sup, store),
                  flushLocal = () =>
                    poolActivity.drain().foreach { case (key, atMs) =>
                      sup
                        .poolId(key)
                        .foreach(id =>
                          store.upsertPoolActivity(id, java.time.Instant.ofEpochMilli(atMs))
                        )
                    },
                  purge = () =>
                    store.purgePoolActivity(
                      java.time.Instant.now().minusSeconds(30L * 24 * 3600)
                    ): Unit,
                  suspend = key =>
                    sup
                      .suspendPool(key, "idle", onBusy = PoolSupervisor.OnBusy.Skip("hibernation"))
                      .attempt
                      .flatMap {
                        // A pool another holder has (a drain): the wiring retries it next sweep.
                        case Left(busy: PoolSupervisor.PoolBusy) => IO.raiseError(busy)
                        case Right(Right(_))                     => IO.pure(Right(()))
                        case Right(Left(e))                      => IO.pure(Left(e.toString))
                        case Left(t) => IO.pure(Left(Option(t.getMessage).getOrElse(t.toString)))
                      },
                  isLeader = () => coordinator.forall(_.isLeader),
                  audit = auditRecorder
                )
                val hibernationFiber = hibernationWiring.fiber

                // Managed-object-store purge worker: deletes the objects under a
                // tombstoned tenant-db prefix once its retention window has passed.
                val managedStoreWiring = new ai.starlake.quack.boot.ManagedStoreWiring(
                  cfg = mgrCfg.managedObjectStore,
                  client = managedStoreClient,
                  due = store.dueManagedPrefixes,
                  markPurged = store.markManagedPrefixPurged,
                  isLeader = () => coordinator.forall(_.isLeader)
                )
                val managedPurgeFiber = managedStoreWiring.fiber

                // Branch TTL expiry sweep (Epic 1), leader-only, inert when branching is off.
                val branchExpiryFiber = ai.starlake.quack.boot.BranchWiring.expiryFiber(
                  mgrCfg.branching,
                  branchService,
                  () => coordinator.forall(_.isLeader)
                )

                val journalFiber =
                  if telemetryStore.enabled then eventJournal.start else IO.unit.start
                val auditPurgeFiber = ai.starlake.quack.boot.TelemetryFibers.auditPurge(
                  telemetryStore,
                  mgrCfg.telemetry,
                  isLeader = () => coordinator.forall(_.isLeader)
                )
                val rollupFiber = ai.starlake.quack.boot.TelemetryFibers.rollup(
                  telemetryStore,
                  mgrCfg.telemetry,
                  isLeader = () => coordinator.forall(_.isLeader)
                )

                // `dispatchers` builds fresh loop closures per call, so it is
                // evaluated exactly once here.
                val moduleDispatcherFibers =
                  moduleEventBus.dispatchers.traverse(_.start)
                val moduleSingletonFibers =
                  singletonTasks.loops(() => coordinator.forall(_.isLeader)).traverse(_.start)

                healthProbe.start(() => sup.list().flatMap(_.nodes), listedNow).flatMap { fiber =>
                  // Allocated, not used: the HA loops start before the other fibers and stop
                  // right after the health probe, ahead of them, so no reconcile pass starts
                  // while a slower cancel waits on work in flight.
                  haRuntime.background.allocated.flatMap { (_, stopHaLoops) =>
                    journalFiber.flatMap { jFiber =>
                      auditPurgeFiber.flatMap { pFiber =>
                        rollupFiber.flatMap { rlFiber =>
                          maintenanceSchedulerFiber.flatMap { msFiber =>
                            maintenanceDrainFiber.flatMap { mdFiber =>
                              autoscaleFiber.flatMap { asFiber =>
                                hibernationFiber.flatMap { hbFiber =>
                                  managedPurgeFiber.flatMap { mpFiber =>
                                    branchExpiryFiber.flatMap { beFiber =>
                                      moduleDispatcherFibers.flatMap { modDispFibers =>
                                        moduleSingletonFibers.flatMap { modSingFibers =>
                                          IO.never[Unit]
                                            .guarantee(
                                              fiber.cancel *> stopHaLoops *> jFiber.cancel *>
                                                pFiber.cancel *>
                                                rlFiber.cancel *> msFiber.cancel *>
                                                mdFiber.cancel *> asFiber.cancel *>
                                                hbFiber.cancel *> mpFiber.cancel *>
                                                beFiber.cancel *>
                                                modDispFibers.traverse_(_.cancel) *>
                                                modSingFibers.traverse_(_.cancel) *>
                                                gracefulShutdown
                                            )
                                        }
                                      }
                                    }
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              case Left(t) =>
                // Never parked: the boot fails, so the process exits non-zero, after releasing the
                // HA leader lock its boot tick may have won (#406).
                ai.starlake.quack.boot.DataPlaneStart.failed(t, coordinator, backend.cleanup())
            }
          }
        }

    val program: IO[ExitCode] =
      MetricsRegistry
        .resource(metricsCfg)
        .use { metricsReg =>
          val bindings =
            new MetricsBindings(
              metricsReg.composite,
              tracker,
              sessions,
              () => sup.list(),
              nodeAuthzStats,
              // Only the HA leader exports the node authz counters (every replica probes every
              // node); a single manager has no coordinator and always leads.
              isLeader = () => coordinator.forall(_.isLeader),
              engineStatsTracker
            )
          val metricsEndpoint = new MetricsEndpoint(metricsReg.prometheus, () => bindings.refresh())
          val stmtInstruments = new StatementInstruments(metricsReg.composite)
          IO.delay(bindings.refresh()) *> runWithMetrics(
            metricsReg,
            metricsEndpoint,
            stmtInstruments
          )
        }
        .as(ExitCode.Success)

    program
