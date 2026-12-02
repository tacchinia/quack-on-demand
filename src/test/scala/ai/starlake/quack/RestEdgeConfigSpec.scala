package ai.starlake.quack

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

// The camelCase ProductHint / ConfigReader givens live in object Main (see RoutingConfigSpec).
import Main.given

/** The `quack-data-edge` block, its boot validation, and the banner line. */
class RestEdgeConfigSpec extends AnyFlatSpec with Matchers:

  private val defaults = ConfigSource.default.at("quack-data-edge").loadOrThrow[RestEdgeConfig]

  /** The router's resume hold as shipped (`quack-flightsql.resumeHoldTimeoutSec`). */
  private val hold =
    ConfigSource.default.at("quack-flightsql").loadOrThrow[FlightConfig].resumeHoldTimeoutSec

  "application.conf" should "ship the quack-data-edge block disabled, with its limits" in {
    defaults.enabled shouldBe false
    defaults.defaultLimit shouldBe 1000
    defaults.maxRows shouldBe 100000
    defaults.maxResponseBytes shouldBe 16L * 1024 * 1024
    defaults.stmtTimeoutSec shouldBe 90
    defaults.maxConcurrentRequests shouldBe 256
    defaults.maxStreamSec shouldBe 600
    defaults.maxConcurrentParquet shouldBe 2
    defaults.corsAllowedOrigins shouldBe ""
    defaults.cors.enabled shouldBe false
    defaults.trustedProxies shouldBe ""
    defaults.trustedProxyCidrs shouldBe Nil
    defaults.authFailuresPerWindow shouldBe 20
    defaults.authWindowSec shouldBe 60
    defaults.authBlockSec shouldBe 300
    defaults.authThrottleMaxEntries shouldBe 100000
    defaults.maxConcurrentPerUser shouldBe 4
  }

  it should "read camelCase overrides through the Main ProductHint" in {
    val cfg = ConfigSource
      .string(
        "quack-data-edge { enabled = true, maxRows = 50, defaultLimit = 10, " +
          "maxConcurrentRequests = 7 }"
      )
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig]
    (cfg.enabled, cfg.maxRows, cfg.defaultLimit, cfg.maxConcurrentRequests) shouldBe
      (true, 50, 10, 7)
  }

  "RestEdgeConfig.validate" should "accept the shipped defaults once enabled" in {
    RestEdgeConfig.validate(defaults.copy(enabled = true), hold) shouldBe Right(())
  }

  it should "skip every check while the edge is disabled" in {
    RestEdgeConfig.validate(
      defaults.copy(defaultLimit = 0, maxConcurrentRequests = 0, stmtTimeoutSec = 1),
      hold
    ) shouldBe Right(())
  }

  it should "refuse each out-of-range number, naming its env var" in {
    val on    = defaults.copy(enabled = true)
    val cases = List(
      on.copy(defaultLimit = 0)        -> "QOD_DATA_EDGE_DEFAULT_LIMIT",
      on.copy(maxRows = 999)           -> "QOD_DATA_EDGE_MAX_ROWS",
      on.copy(maxResponseBytes = 1023) -> "QOD_DATA_EDGE_MAX_RESPONSE_BYTES",
      on.copy(maxResponseBytes = RestEdgeConfig.MaxResponseBytes + 1) ->
        "QOD_DATA_EDGE_MAX_RESPONSE_BYTES",
      on.copy(stmtTimeoutSec = 0)         -> "QOD_DATA_EDGE_STMT_TIMEOUT_SEC",
      on.copy(maxConcurrentRequests = 0)  -> "QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS",
      on.copy(maxStreamSec = 0)           -> "QOD_DATA_EDGE_MAX_STREAM_SEC",
      on.copy(maxConcurrentParquet = 0)   -> "QOD_DATA_EDGE_MAX_CONCURRENT_PARQUET",
      on.copy(authFailuresPerWindow = 0)  -> "QOD_DATA_EDGE_AUTH_FAILURES_PER_WINDOW",
      on.copy(authWindowSec = 0)          -> "QOD_DATA_EDGE_AUTH_WINDOW_SEC",
      on.copy(authBlockSec = 0)           -> "QOD_DATA_EDGE_AUTH_BLOCK_SEC",
      on.copy(authThrottleMaxEntries = 0) -> "QOD_DATA_EDGE_AUTH_THROTTLE_MAX_ENTRIES",
      on.copy(maxConcurrentPerUser = 0)   -> "QOD_DATA_EDGE_MAX_CONCURRENT_PER_USER"
    )
    cases.foreach { case (cfg, env) =>
      withClue(env) {
        val msg = RestEdgeConfig.validate(cfg, hold).left.toOption.getOrElse("")
        msg should include(env)
        msg should startWith("quack-data-edge: ")
      }
    }
  }

  it should "refuse a statement wait that does not outlast the router's resume hold" in {
    val on = defaults.copy(enabled = true)
    hold shouldBe 60L
    on.stmtTimeoutSec.toLong should be > hold
    for wait <- List(60, 30) do
      val msg = RestEdgeConfig.validate(on.copy(stmtTimeoutSec = wait), 60L).left.toOption
      withClue(wait) {
        msg.getOrElse("") should include("QOD_DATA_EDGE_STMT_TIMEOUT_SEC")
        msg.getOrElse("") should include("PROXY_RESUME_HOLD_TIMEOUT_SEC")
      }
    RestEdgeConfig.validate(on.copy(stmtTimeoutSec = 61), 60L) shouldBe Right(())
    // A lowered hold admits a lowered wait.
    RestEdgeConfig.validate(on.copy(stmtTimeoutSec = 30), 20L) shouldBe Right(())
  }

  it should "refuse a stream deadline shorter than the statement wait" in {
    val on  = defaults.copy(enabled = true)
    val msg = RestEdgeConfig.validate(on.copy(maxStreamSec = 89), hold).left.toOption.getOrElse("")
    msg should include("QOD_DATA_EDGE_MAX_STREAM_SEC (89)")
    msg should include("QOD_DATA_EDGE_STMT_TIMEOUT_SEC (90)")
    RestEdgeConfig.validate(on.copy(maxStreamSec = 90), hold) shouldBe Right(())
  }

  it should "read maxStreamSec and maxConcurrentParquet as camelCase overrides" in {
    ConfigSource
      .string("quack-data-edge { maxStreamSec = 120, maxConcurrentParquet = 5 }")
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig] match
      case c => (c.maxStreamSec, c.maxConcurrentParquet) shouldBe (120, 5)
  }

  it should "refuse a malformed CORS origin or a star among origins, naming its env var" in {
    val on = defaults.copy(enabled = true)
    for raw <- List("example.com", "https://a.example/path", "*, https://a.example") do
      withClue(raw) {
        val msg = RestEdgeConfig.validate(on.copy(corsAllowedOrigins = raw), hold).left.toOption
        msg.getOrElse("") should include("QOD_DATA_EDGE_CORS_ALLOWED_ORIGINS")
        msg.getOrElse("") should startWith("quack-data-edge: ")
      }
    RestEdgeConfig.validate(on.copy(corsAllowedOrigins = "https://app.example.com"), hold) shouldBe
      Right(())
    RestEdgeConfig.validate(on.copy(corsAllowedOrigins = "*"), hold) shouldBe Right(())
    // A disabled edge is never checked.
    RestEdgeConfig.validate(defaults.copy(corsAllowedOrigins = "nope"), hold) shouldBe Right(())
  }

  it should "read corsAllowedOrigins as a camelCase override, parsed once into cors" in {
    val c = ConfigSource
      .string("""quack-data-edge { corsAllowedOrigins = "https://App.example.com:443" }""")
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig]
    c.cors.origins shouldBe Set("https://app.example.com")
  }

  it should "refuse an unparsable trusted proxy list, naming its env var, and parse a good one" in {
    val on = defaults.copy(enabled = true)
    for raw <- List("10.0.0.0/33", "not-a-cidr", "10.0.0.0/8, bogus") do
      withClue(raw) {
        val msg = RestEdgeConfig.validate(on.copy(trustedProxies = raw), hold).left.toOption
        msg.getOrElse("") should include("QOD_DATA_EDGE_TRUSTED_PROXIES")
        msg.getOrElse("") should startWith("quack-data-edge: ")
      }
    val good = on.copy(trustedProxies = "10.0.0.0/8, fd00::/8")
    RestEdgeConfig.validate(good, hold) shouldBe Right(())
    good.trustedProxyCidrs.map(_.toString) shouldBe List("10.0.0.0/8", "fd00::/8")
    // A disabled edge is never checked.
    RestEdgeConfig.validate(defaults.copy(trustedProxies = "nope"), hold) shouldBe Right(())
  }

  it should "refuse a trusted proxy list that trusts every address" in {
    // Any client could then write its own throttle key in X-Forwarded-For.
    val on = defaults.copy(enabled = true)
    for raw <- List("0.0.0.0/0", "::/0", "10.0.0.0/8, 0.0.0.0/0") do
      withClue(raw) {
        val msg = RestEdgeConfig.validate(on.copy(trustedProxies = raw), hold).left.toOption
        msg.getOrElse("") should include("QOD_DATA_EDGE_TRUSTED_PROXIES must not hold a /0 range")
      }
    RestEdgeConfig.validate(on.copy(trustedProxies = "0.0.0.0/1"), hold) shouldBe Right(())
  }

  it should "refuse a per-user cap above the edge's in-flight cap" in {
    val on  = defaults.copy(enabled = true, maxConcurrentRequests = 8)
    val msg = RestEdgeConfig
      .validate(on.copy(maxConcurrentPerUser = 9), hold)
      .left
      .toOption
      .getOrElse("")
    msg should include("QOD_DATA_EDGE_MAX_CONCURRENT_PER_USER (9)")
    msg should include("QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS (8)")
    RestEdgeConfig.validate(on.copy(maxConcurrentPerUser = 8), hold) shouldBe Right(())
    ConfigSource
      .string("quack-data-edge { maxConcurrentPerUser = 2 }")
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig]
      .maxConcurrentPerUser shouldBe 2
  }

  it should "refuse a failure allowance past its bound, and a JWT verification cap out of range" in {
    val on = defaults.copy(enabled = true)
    defaults.maxOidcVerificationsPerTenant shouldBe 16
    def refusal(cfg: RestEdgeConfig) =
      RestEdgeConfig.validate(cfg, hold).left.toOption.getOrElse("")
    refusal(on.copy(authFailuresPerWindow = RestEdgeConfig.MaxAuthFailuresPerWindow + 1)) should
      include(s"QOD_DATA_EDGE_AUTH_FAILURES_PER_WINDOW must be <= 10000")
    RestEdgeConfig.validate(on.copy(authFailuresPerWindow = 10000), hold) shouldBe Right(())
    refusal(on.copy(maxOidcVerificationsPerTenant = 0)) should
      include("QOD_DATA_EDGE_MAX_OIDC_VERIFICATIONS_PER_TENANT must be >= 1")
    // Above the edge's own cap it is capped there, never refused: a lowered
    // maxConcurrentRequests keeps booting with the default.
    val capped = on.copy(maxConcurrentRequests = 8, maxConcurrentPerUser = 4)
    RestEdgeConfig.validate(capped, hold) shouldBe Right(())
    capped.oidcVerificationsPerTenant shouldBe 8
    on.oidcVerificationsPerTenant shouldBe 16
    ConfigSource
      .string("quack-data-edge { maxOidcVerificationsPerTenant = 3 }")
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig]
      .maxOidcVerificationsPerTenant shouldBe 3
  }

  it should "warn at boot while the edge is on and trusts no proxy" in {
    defaults.noTrustedProxiesWarning shouldBe None // off: nothing to say
    val w = defaults.copy(enabled = true).noTrustedProxiesWarning
    w shouldBe Some(RestEdgeConfig.NoTrustedProxiesWarning)
    w.get should include("QOD_DATA_EDGE_TRUSTED_PROXIES")
    w.get should include("X-Forwarded-For")
    defaults.copy(enabled = true, trustedProxies = "10.0.0.0/8").noTrustedProxiesWarning shouldBe
      None
  }

  it should "read the throttle keys as camelCase overrides" in {
    val c = ConfigSource
      .string(
        """quack-data-edge { trustedProxies = "192.0.2.0/24", authFailuresPerWindow = 5, """ +
          "authWindowSec = 10, authBlockSec = 30, authThrottleMaxEntries = 50 }"
      )
      .withFallback(ConfigSource.default)
      .at("quack-data-edge")
      .loadOrThrow[RestEdgeConfig]
    (c.trustedProxies, c.authFailuresPerWindow, c.authWindowSec, c.authBlockSec) shouldBe
      ("192.0.2.0/24", 5, 10, 30)
    c.authThrottleMaxEntries shouldBe 50
  }

  private val meta = Map("pgHost" -> "localhost", "pgPort" -> "5432", "dbName" -> "qod")

  "the banner" should "carry the data edge line on the manager port, next to the SQL ACL line" in {
    val b = Banner.startup(
      meta,
      "0.0.0.0",
      20900,
      "0.0.0.0",
      31338,
      tlsEnabled = true,
      dataEdge = true
    )
    b should include(
      "   REST (data)   : http://localhost:20900/data/v1  (PAT or tenant OIDC bearer, read-only)"
    )
    b.indexOf("REST (data)") should be < b.indexOf("SQL ACL")
  }

  it should "print the host and port it is given" in {
    Banner.restLine("127.0.0.1", 40000) should include("http://127.0.0.1:40000/data/v1")
  }

  it should "print no REST line while the edge is disabled" in {
    Banner
      .startup(
        meta,
        "0.0.0.0",
        20900,
        "0.0.0.0",
        31338,
        true
      ) should not
    include("REST (data)")
  }
