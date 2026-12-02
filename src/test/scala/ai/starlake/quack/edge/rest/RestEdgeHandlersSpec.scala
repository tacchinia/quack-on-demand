package ai.starlake.quack.edge.rest

import ai.starlake.quack.{FlightConfig, RestEdgeConfig}
import ai.starlake.quack.Main.given
import ai.starlake.quack.edge.{QueryResult, RouterFailure}
import ai.starlake.quack.edge.adapter.{NodeLoadTracker, TestArrow}
import ai.starlake.quack.edge.policy.ProtectedWriteGuard
import ai.starlake.quack.edge.rest.RestEdgeHandlers.Route
import ai.starlake.quack.model.{
  PoolKey,
  RoleDistribution,
  SqlLiterals,
  StatementKind,
  Tenant,
  TenantDb,
  TenantDbKind
}
import ai.starlake.quack.observability.metrics.RestEdgeInstruments
import ai.starlake.quack.ondemand.PoolSupervisor
import ai.starlake.quack.ondemand.api.{CatalogPreviewHandlers, ErrorResponse, ExecCaller}
import ai.starlake.quack.ondemand.auth.{PatPrincipal, SessionScope, TokenRestriction}
import ai.starlake.quack.ondemand.catalog.DuckLakeCatalogReader
import ai.starlake.quack.ondemand.runtime.testkit.StubQuackBackend
import ai.starlake.quack.ondemand.state.{InMemoryControlPlaneStore, PoolPermission, RbacUser}
import ai.starlake.quack.route.StatementClassifier
import ch.qos.logback.classic.{Level, Logger as LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cats.effect.IO
import cats.effect.unsafe.{IORuntime, Scheduler}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.parse
import org.apache.arrow.vector.VectorUnloader
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory
import pureconfig.ConfigSource
import sttp.model.{Header, StatusCode}

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The REST edge over the executor seam, without the wire.
  *
  * The executor is a recording stub in the shape of `McpDataToolsSpec.capturingExecutor`: it keeps
  * every `(caller, poolKey, sql)` it is handed and answers canned Arrow data built with
  * [[TestArrow]], keyed on the statement's shape (probe, listing, data) and its three-part name.
  * The supervisor is the in-memory one the MCP specs use; the PAT resolver is a map. The edge's two
  * executors (recording, and the unrecording one for the probe) share the stub; each call notes
  * which one it came through.
  */
class RestEdgeHandlersSpec extends AnyFlatSpec with Matchers:

  // ---- principals -------------------------------------------------------------------------------

  private val Token      = "qod_pat_alice"
  private val SuperToken = "qod_pat_root"
  private val OtherToken = "qod_pat_bob"
  // A second token of alice's, and one of carol's (another user of acme).
  private val Token2     = "qod_pat_alice2"
  private val CarolToken = "qod_pat_carol"

  private def principal(tenant: Option[String], r: TokenRestriction, patId: String) =
    PatPrincipal(
      user = RbacUser(s"u-$patId", tenant, "alice", "user"),
      patId = patId,
      scope = SessionScope(superuser = tenant.isEmpty, manageableTenants = Set.empty),
      isAdmin = tenant.isEmpty,
      restriction = r
    )

  // ---- control plane ----------------------------------------------------------------------------

  private lazy val store = new InMemoryControlPlaneStore()

  private lazy val sup: PoolSupervisor =
    val s = new PoolSupervisor(
      StubQuackBackend.noop(),
      new NodeLoadTracker(unchecked = NodeLoadTracker.Unchecked.Routed),
      store,
      duckLakeInitializer = (_, _, _) => ()
    )
    def ok[A](io: IO[Either[?, A]]): A =
      io.unsafeRunSync().fold(e => throw new IllegalStateException(e.toString), identity)
    List("acme", "globex").foreach(t => ok(s.createTenant(Tenant(t))))
    val lakeMeta = Map(
      "pgHost"     -> "localhost",
      "pgPort"     -> "5432",
      "pgUser"     -> "postgres",
      "pgPassword" -> "unused",
      "schemaName" -> "main"
    )
    val lake = ok(
      s.createTenantDb(
        "acme",
        "lake",
        TenantDbKind.DuckLake,
        lakeMeta,
        "/tmp/qod-rest-h/lake",
        writerTrusted = true
      )
    )
    ok(
      s.createTenantDb(
        "acme",
        "file",
        TenantDbKind.DuckDbFile,
        Map("dbName" -> "acme_file", "schemaName" -> "main"),
        "/tmp/qod-rest-h/file",
        writerTrusted = true
      )
    )
    ok(s.createTenantDb("acme", "mem", TenantDbKind.InMemory, Map.empty, "", writerTrusted = true))
    ok(
      s.createTenantDb("acme", "vault", TenantDbKind.InMemory, Map.empty, "", writerTrusted = true)
    )
    ok(s.createTenantDb("acme", "cold", TenantDbKind.InMemory, Map.empty, "", writerTrusted = true))
    s.registerBranchTenantDb(
      TenantDb(
        id = "td-branch",
        tenantId = lake.tenantId,
        name = "acme_lake__br_0123abcd",
        kind = TenantDbKind.DuckLake,
        metastore = lakeMeta + ("catalogAlias" -> "acme_lake"),
        dataPath = "/tmp/qod-rest-h/lake__br_0123abcd",
        branchOf = Some(lake.id)
      )
    ).fold(e => throw new IllegalStateException(e.toString), identity)
    List(
      PoolKey("acme", "acme_lake", "sales"),
      PoolKey("acme", "acme_lake", "batch"),
      PoolKey("acme", "acme_file", "fpool"),
      PoolKey("acme", "acme_mem", "mpool"),
      PoolKey("acme", "acme_vault", "vpool"),
      PoolKey("acme", "acme_cold", "cpool")
    ).foreach(k => s.createPool(k, RoleDistribution(0, 0, 1)).unsafeRunSync())
    // A branch's pool carries a manager-made name, which the naming rule of user pools refuses.
    s.createPool(
      PoolKey("acme", "acme_lake__br_0123abcd", "__br_0123abcd"),
      RoleDistribution(0, 0, 1),
      internalName = true
    ).unsafeRunSync()
    // Hibernated: no node, the state a request finds before the router's resume.
    ok(s.suspendPool(ColdKey, "idle"))
    // The handshake's users: alice holds every pool of acme (a default user's tenant-wide grant),
    // carol only `sales`, which the default pick would otherwise skip for `batch`.
    store.upsertUserIdentity(RbacUser("u-pat-1", Some("acme"), "alice", "user"))
    store.upsertUserIdentity(RbacUser("u-pat-carol", Some("acme"), "carol", "user"))
    store.insertPoolPermission(PoolPermission("pp-alice", "acme", userId = Some("u-pat-1")))
    val lakePools = store.listPools(lake.id)
    store.insertPoolPermission(
      PoolPermission(
        "pp-carol",
        "acme",
        poolId = lakePools.find(_.name == "sales").map(_.id),
        userId = Some("u-pat-carol")
      )
    )
    // dave holds no grant of his own: his pool access comes from the group `analysts`, which only
    // the bearer JWT names (the REST edge's OIDC bearer).
    store.upsertUserIdentity(RbacUser("u-dave", Some("acme"), "dave", "user"))
    val analysts = ok(s.createGroup("acme", "analysts"))
    s.restore()
    ok(s.grantPoolPermission("acme", None, None, Some(analysts.id)))
    s

  private val ColdKey = PoolKey("acme", "acme_cold", "cpool")

  /** DuckLake snapshots: 2..7 exist, the tag `v1` points at 4, any timestamp resolves to 5;
    * `v_customer` is a view.
    */
  private val reader: DuckLakeCatalogReader = new DuckLakeCatalogReader(null):
    override def maxSnapshotId(): Option[Long]                           = Some(7L)
    override def snapshotExists(id: Long): Boolean                       = id >= 2 && id <= 7
    override def snapshotAtOrBefore(ts: java.time.Instant): Option[Long] = Some(5L)
    override def viewEverNamed(schema: String, name: String): Boolean    = name == "v_customer"

  private val tags: (String, String, String) => Option[Long] =
    (_, _, tag) => Option.when(tag == "v1")(4L)

  // ---- executor stub ----------------------------------------------------------------------------

  /** One executor call; `recorded` says it came through the recording executor. */
  final case class Call(caller: ExecCaller, poolKey: PoolKey, sql: String, recorded: Boolean)

  private type Responder = String => IO[Either[RouterFailure, QueryResult]]

  private val NameRe = "\"([^\"]+)\"\\.\"([^\"]+)\"\\.\"([^\"]+)\"".r

  /** The probe's columns per table name. `ghost` is missing, `hidden` is ungranted. */
  private val tableColumns: Map[String, String] = Map(
    "customer"   -> "1::INTEGER AS c_id, 'a' AS c_email, 'X' AS c_region",
    "v_customer" -> "1::INTEGER AS c_id, 'a' AS c_email",
    "fmt_t"      -> "1::INTEGER AS id, 'x' AS format",
    "pool_t"     -> "1::INTEGER AS id, 'x' AS pool",
    "tag_t"      -> "1::INTEGER AS id, 'x' AS \"asOfTag\"",
    "nested_t"   -> "1::INTEGER AS id, [1, 2] AS xs",
    "limit_t"    -> "1::INTEGER AS id, 5 AS \"limit\""
  )

  private def result(
      sql: String,
      closes: AtomicInteger,
      node: String = "n-data"
  ): IO[Either[RouterFailure, QueryResult]] =
    IO(Right(QueryResult(TestArrow.readerFor(sql), () => closes.incrementAndGet(): Unit, node, 1L)))

  /** Canned answers: probe -> the table's schema from node `n-probe`, listings -> fixed rows, data
    * -> `dataRows` rows of the customer shape from node `n-data`.
    */
  private def defaultResponder(closes: AtomicInteger, dataRows: Int): Responder = sql =>
    val name = NameRe.findFirstMatchIn(sql).map(_.group(3))
    if sql.contains("information_schema.schemata") then
      result("SELECT * FROM (VALUES ('main'), ('sales')) t(schema_name)", closes)
    else if sql.startsWith("SELECT table_type FROM information_schema.tables") then
      // The table detail's type lookup, matched on the name.
      val kind =
        if sql.contains("lower('v_customer')") then "'VIEW'"
        else if sql.contains("lower('customer')") then "'BASE TABLE'"
        else ""
      result(
        if kind.isEmpty then "SELECT 'x' AS table_type WHERE false"
        else s"SELECT $kind AS table_type",
        closes
      )
    else if sql.contains("information_schema.tables") then
      if sql.contains("'empty'") then
        result("SELECT 'x' AS table_name, 'BASE TABLE' AS table_type WHERE false", closes)
      else
        result(
          "SELECT * FROM (VALUES ('customer', 'BASE TABLE'), ('v_customer', 'VIEW')) " +
            "t(table_name, table_type)",
          closes
        )
    else if sql.startsWith("SELECT * FROM") && sql.endsWith("LIMIT 0") then
      name match
        case Some("hidden") =>
          IO.pure(Left(RouterFailure.AccessDenied("access denied: acme_lake.main.hidden")))
        case Some(n) if tableColumns.contains(n) =>
          result(s"SELECT ${tableColumns(n)} WHERE false", closes, node = "n-probe")
        case _ =>
          IO.pure(Left(RouterFailure.NotFound("permanent failure: Table does not exist")))
    else
      result(
        s"SELECT range::INTEGER AS c_id, 'e' || range AS c_email, 'X' AS c_region " +
          s"FROM range($dataRows)",
        closes
      )

  final class Fixture(
      val handlers: RestEdgeHandlers,
      val calls: ListBuffer[Call],
      val limiter: UserLimiter
  ):
    val closes = new AtomicInteger()

    /** DuckLake catalog lookups (snapshot and view resolution) made so far. */
    val catalogs = new AtomicInteger()

    /** How many times the PAT store was asked. */
    val patLookups = new AtomicInteger()

  private val baseCfg = RestEdgeConfig(
    enabled = true,
    defaultLimit = 1000,
    maxRows = 100000,
    maxResponseBytes = 64L * 1024 * 1024,
    stmtTimeoutSec = 60,
    maxConcurrentRequests = 16
  )

  private def fixture(
      restriction: TokenRestriction = TokenRestriction.Unrestricted,
      cfg: RestEdgeConfig = baseCfg,
      dataRows: Int = 3,
      respond: Option[AtomicInteger => Responder] = None,
      stmtTimeout: Option[FiniteDuration] = None,
      catalog: DuckLakeCatalogReader = reader,
      pageBudget: RestPageBudget = RestPageBudget.Unbounded,
      oidc: Map[(String, String), RestPrincipal] = Map.empty,
      oidcResolver: Option[RestAuth.OidcResolver] = None,
      parquet: Boolean = true,
      metrics: RestEdgeInstruments = RestEdgeInstruments.noop,
      throttle: Option[AuthThrottle] = None,
      limiter: Option[UserLimiter] = None
  ): Fixture =
    val calls                           = ListBuffer.empty[Call]
    val pats: Map[String, PatPrincipal] = Map(
      Token      -> principal(Some("acme"), restriction, "pat-1"),
      SuperToken -> principal(None, TokenRestriction.Unrestricted, "pat-root"),
      OtherToken -> principal(Some("globex"), TokenRestriction.Unrestricted, "pat-bob"),
      Token2     -> principal(Some("acme"), restriction, "pat-2")
        .copy(user = RbacUser("u-pat-1", Some("acme"), "alice", "user")),
      CarolToken -> principal(Some("acme"), restriction, "pat-carol")
    )
    val lim         = limiter.getOrElse(UserLimiter(cfg))
    var fx: Fixture = null
    def executor(recorded: Boolean): CatalogPreviewHandlers.PreviewExecutor =
      (caller, key, sql) =>
        IO(calls.synchronized(calls += Call(caller, key, sql, recorded))) *>
          respond.fold(defaultResponder(fx.closes, dataRows))(_(fx.closes))(sql)
    fx = new Fixture(
      new RestEdgeHandlers(
        cfg,
        sup,
        t => { fx.patLookups.incrementAndGet(); pats.get(t) },
        executor(recorded = true),
        executor(recorded = false),
        (_, _) => { fx.catalogs.incrementAndGet(); catalog },
        tags,
        stmtTimeout = stmtTimeout,
        pageBudget = pageBudget,
        resolveOidc =
          oidcResolver.getOrElse((t, jwt) => oidc.get((t, jwt)).toRight(RestError.Unauthorized)),
        parquetAvailable = parquet,
        metrics = metrics,
        throttle = throttle,
        limiter = Some(lim)
      ),
      calls,
      lim
    )
    fx

  // ---- request helpers --------------------------------------------------------------------------

  private def req(
      query: String = "",
      auth: List[String] = List(s"Bearer $Token"),
      accept: Option[String] = None,
      client: String = RestClientKey.Unknown
  ) = RestRequest(auth, accept, query, "rid-0001", client = client)

  private type Out = Either[(StatusCode, List[Header], ErrorResponse), RestOk]

  private def rows(fx: Fixture, table: String, query: String = "", db: String = "acme_lake") =
    fx.handlers.rows("acme", db, "main", table, req(query)).unsafeRunSync()

  private def okOf(out: Out): RestOk = out.fold(e => fail(s"expected 200, got $e"), identity)

  private def errOf(out: Out): (StatusCode, List[Header], ErrorResponse) =
    out.fold(identity, ok => fail(s"expected an error, got ${ok.body}"))

  private def header(hs: List[Header], name: String): Option[String] =
    hs.find(_.name.equalsIgnoreCase(name)).map(_.value)

  private def json(body: String): Json = parse(body).fold(e => fail(e.toString), identity)

  private def dataSql(fx: Fixture): String = fx.calls.last.sql

  // ---- happy path -------------------------------------------------------------------------------

  "the rows endpoint" should "serve JSON built by one probe and one data statement" in {
    val fx  = fixture()
    val out = okOf(rows(fx, "customer"))
    json(out.body).asArray.map(_.size) shouldBe Some(3)
    header(out.headers, "Content-Type") shouldBe Some("application/json")
    fx.calls.size shouldBe 2
    fx.calls.head.sql should endWith("LIMIT 0")
    fx.calls.last.sql should startWith("SELECT * FROM")
  }

  it should "hand the executor a rest caller for the PAT, never an unrestricted one" in {
    val r  = TokenRestriction.Unrestricted.copy(maxRows = Some(500))
    val fx = fixture(restriction = r)
    okOf(rows(fx, "customer"))
    fx.calls.foreach { c =>
      c.caller.source shouldBe "rest-data"
      c.caller.edge shouldBe "rest-data"
      c.caller.patId shouldBe Some("pat-1")
      c.caller.connectionId shouldBe "rest-pat-1"
      c.caller.identity shouldBe "alice"
      c.caller.restriction shouldBe r
      c.caller.restriction should not be TokenRestriction.Unrestricted
    }
  }

  it should "read the current state with no AT, showing the snapshot the page was read at" in {
    val fx  = fixture()
    val out = okOf(rows(fx, "customer"))
    fx.calls.map(_.sql).foreach(_ should not include "AT (")
    header(out.headers, "X-QoD-Snapshot") shouldBe Some("7")
  }

  it should "pin only on asOf*: the probe at the current state, then probe and data at the snapshot" in {
    val pinned = fixture()
    val out    = okOf(rows(pinned, "customer", "asOf=3"))
    pinned.calls.map(_.sql.contains("AT (VERSION => 3)")) shouldBe List(false, true, true)
    pinned.calls.take(2).foreach(_.sql should endWith("LIMIT 0"))
    header(out.headers, "X-QoD-Snapshot") shouldBe Some("3")
    val tagged = fixture()
    header(okOf(rows(tagged, "customer", "asOfTag=v1")).headers, "X-QoD-Snapshot") shouldBe
      Some("4")
  }

  it should "answer the guard's unstable-history refusal of a pinned read as invalid_selector (#236)" in {
    // The router's time-travel guard refuses a policy holder's read at a snapshot of a table
    // renamed or recreated since; the probe at the current state succeeded.
    val reason =
      "access denied: customer, or one of its columns, was renamed, dropped or recreated in the " +
        "history the catalog holds; under a column or row policy it cannot be read with time travel"
    ProtectedWriteGuard.isUnstableHistoryRefusal(reason) shouldBe true
    val refusing: AtomicInteger => Responder = closes =>
      sql =>
        if sql.contains("AT (VERSION") then IO.pure(Left(RouterFailure.AccessDenied(reason)))
        else defaultResponder(closes, 3)(sql)
    // Page 1 shows the snapshot; page 2 sends it back.
    val first = okOf(rows(fixture(respond = Some(refusing)), "customer"))
    val snap  = header(first.headers, "X-QoD-Snapshot")
    snap shouldBe Some("7")
    List(Route.Rows, Route.Table).foreach { route =>
      val fx = fixture(respond = Some(refusing))
      val e  =
        if route == Route.Rows then errOf(rows(fx, "customer", s"asOf=${snap.get}"))
        else
          errOf(
            fx.handlers
              .table("acme", "acme_lake", "main", "customer", req(s"asOf=${snap.get}"))
              .unsafeRunSync()
          )
      (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_selector")
      e._3.message shouldBe RestEdgeHandlers.UnstableHistoryMessage
      // No data statement after the refused probe.
      fx.calls.map(_.sql.endsWith("LIMIT 0")) shouldBe List(true, true)
    }
    // Any other refusal of the pinned probe stays the 404: the object may not exist there.
    val gone: AtomicInteger => Responder = closes =>
      sql =>
        if sql.contains("AT (VERSION") then
          IO.pure(Left(RouterFailure.AccessDenied("access denied: acme_lake.main.customer")))
        else defaultResponder(closes, 3)(sql)
    errOf(rows(fixture(respond = Some(gone)), "customer", "asOf=3"))._1 shouldBe
      StatusCode.NotFound
  }

  it should "leave X-QoD-Snapshot out when a commit landed while the page was read" in {
    val moving = new DuckLakeCatalogReader(null):
      private val next                           = new AtomicInteger(7)
      override def maxSnapshotId(): Option[Long] = Some(next.getAndIncrement().toLong)
      override def viewEverNamed(schema: String, name: String): Boolean = false
    val fx  = fixture(catalog = moving)
    val out = okOf(rows(fx, "customer"))
    json(out.body).asArray.map(_.size) shouldBe Some(3)
    header(out.headers, "X-QoD-Snapshot") shouldBe None
    header(out.headers, "Cache-Control") shouldBe Some("private, no-cache")
  }

  it should "pin the data statement to the node that answered the probe" in {
    val fx = fixture()
    okOf(rows(fx, "customer"))
    fx.calls.head.caller.preferredNode shouldBe None
    fx.calls.last.caller.preferredNode shouldBe Some("n-probe")
  }

  it should "mark responses private per Authorization, cacheable only when asOf pins them" in {
    val current = okOf(rows(fixture(), "customer"))
    header(current.headers, "Cache-Control") shouldBe Some("private, no-cache")
    header(current.headers, "Vary") shouldBe Some("Authorization, Accept")
    List("asOf=3", "asOfTag=v1").foreach { q =>
      header(okOf(rows(fixture(), "customer", q)).headers, "Cache-Control") shouldBe
        Some("private, max-age=300")
    }
    // A timestamp resolves to whatever snapshot is current at that instant: not immutable.
    header(
      okOf(rows(fixture(), "customer", "asOfTs=2026-01-01T00:00:00Z")).headers,
      "Cache-Control"
    ) shouldBe Some("private, no-cache")
  }

  it should "vary every answer on Accept as well as Authorization, since the format is negotiated" in {
    val fx  = fixture()
    val all = List(
      fx.handlers.schemas("acme", "acme_lake", req("format=csv")),
      fx.handlers.tables("acme", "acme_lake", "main", req()),
      fx.handlers.table("acme", "acme_lake", "main", "customer", req()),
      fx.handlers.rows("acme", "acme_lake", "main", "customer", req(accept = Some("text/csv")))
    ).map(r => okOf(r.unsafeRunSync()))
    all.map(ok => header(ok.headers, "Vary")) shouldBe List.fill(4)(Some("Authorization, Accept"))
  }

  it should "serve CSV when asked by format or by Accept" in {
    val byParam = okOf(rows(fixture(), "customer", "format=csv"))
    header(byParam.headers, "Content-Type") shouldBe Some("text/csv; charset=utf-8")
    byParam.body should startWith("c_id,c_email,c_region\r\n")
    val fx       = fixture()
    val byAccept =
      fx.handlers.rows("acme", "acme_lake", "main", "customer", req(accept = Some("text/csv")))
    okOf(byAccept.unsafeRunSync()).body should startWith("c_id,")
  }

  it should "run the schema probe unrecorded and the data statement recorded" in {
    val fx = fixture()
    okOf(rows(fx, "customer"))
    fx.calls.map(c => (c.sql.endsWith("LIMIT 0"), c.recorded)) shouldBe
      List((true, false), (false, true))
    val detail = fixture()
    okOf(detail.handlers.table("acme", "acme_lake", "main", "customer", req()).unsafeRunSync())
    detail.calls.map(c => (c.sql.endsWith("LIMIT 0"), c.recorded)) shouldBe
      List((true, false), (false, true))
  }

  it should "cut a page at the byte cap at a row boundary, flagging it truncated" in {
    // Each row of the stub's data is {"c_id":n,"c_email":"en","c_region":"X"}.
    val cfg = baseCfg.copy(maxResponseBytes = 100)
    val fx  = fixture(cfg = cfg, dataRows = 10)
    val out = okOf(rows(fx, "customer", "limit=5&order=c_id"))
    out.bytes.length should be <= 100
    out.bytes.length shouldBe out.body.getBytes("UTF-8").length
    val got = json(out.body).asArray.map(_.size).getOrElse(0)
    got should (be > 0 and be < 5)
    header(out.headers, "X-QoD-Truncated") shouldBe Some("true")
    header(out.headers, "Content-Range") shouldBe Some(s"0-${got - 1}/*")
    fx.closes.get shouldBe 2
  }

  it should "close every result exactly once" in {
    val fx = fixture()
    okOf(rows(fx, "customer"))
    fx.closes.get shouldBe 2
  }

  "the listings" should "list schemas as name objects, in JSON and CSV" in {
    val fx  = fixture()
    val out = okOf(fx.handlers.schemas("acme", "acme_lake", req()).unsafeRunSync())
    json(out.body) shouldBe Json.arr(
      Json.obj("name" -> Json.fromString("main")),
      Json.obj("name" -> Json.fromString("sales"))
    )
    fx.calls.head.sql should include("'acme_lake'")
    fx.calls.foreach(_.caller.source shouldBe "rest-data")
    fx.calls.foreach(_.recorded shouldBe true)
    val csv = okOf(fx.handlers.schemas("acme", "acme_lake", req("format=csv")).unsafeRunSync())
    csv.body shouldBe "name\r\nmain\r\nsales\r\n"
    fx.closes.get shouldBe 2
  }

  it should "list tables and views with their type" in {
    val out =
      okOf(fixture().handlers.tables("acme", "acme_lake", "main", req()).unsafeRunSync())
    json(out.body) shouldBe Json.arr(
      Json.obj("name" -> Json.fromString("customer"), "type"   -> Json.fromString("table")),
      Json.obj("name" -> Json.fromString("v_customer"), "type" -> Json.fromString("view"))
    )
  }

  it should "describe one table with the columns the probe returned" in {
    val fx  = fixture()
    val out =
      okOf(fx.handlers.table("acme", "acme_lake", "main", "customer", req()).unsafeRunSync())
    json(out.body) shouldBe Json.obj(
      "name"    -> Json.fromString("customer"),
      "type"    -> Json.fromString("table"),
      "columns" -> Json.arr(
        Json.obj("name" -> Json.fromString("c_id"), "type"     -> Json.fromString("INTEGER")),
        Json.obj("name" -> Json.fromString("c_email"), "type"  -> Json.fromString("VARCHAR")),
        Json.obj("name" -> Json.fromString("c_region"), "type" -> Json.fromString("VARCHAR"))
      )
    )
    header(out.headers, "X-QoD-Snapshot") shouldBe Some("7")
    fx.calls.head.sql should endWith("LIMIT 0")
  }

  it should "refuse the rows vocabulary on the listing and detail endpoints" in {
    val fx = fixture()
    List("limit=5", "c_id=eq.1", "select=c_id").foreach { q =>
      errOf(
        fx.handlers.table("acme", "acme_lake", "main", "customer", req(q)).unsafeRunSync()
      )._3.error shouldBe "invalid_parameter"
      errOf(fx.handlers.schemas("acme", "acme_lake", req(q)).unsafeRunSync())._3.error shouldBe
        "invalid_parameter"
    }
    fx.calls shouldBe empty
  }

  // ---- tools axis -------------------------------------------------------------------------------

  "the tools axis" should "admit no restriction and a list naming rest, and refuse any other" in {
    def withTools(t: Option[Set[String]]) =
      fixture(TokenRestriction.Unrestricted.copy(tools = t))
    rows(withTools(None), "customer").isRight shouldBe true
    rows(withTools(Some(Set("rest"))), "customer").isRight shouldBe true
    val refused = withTools(Some(Set("run_sql")))
    val e       = errOf(rows(refused, "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.Forbidden, "forbidden")
    refused.calls shouldBe empty
  }

  it should "admit a branchOnly token, whose every statement classifies as a SELECT" in {
    val fx = fixture(TokenRestriction.Unrestricted.copy(branchOnly = true))
    okOf(rows(fx, "customer", "c_region=eq.X&order=c_id.desc&limit=2"))
    fx.calls.toList.map(c => StatementClassifier.classify(c.sql)).distinct shouldBe
      List(StatementKind.Select)
  }

  // ---- credentials ------------------------------------------------------------------------------

  "the credentials" should "answer a superuser PAT byte-identically to a garbage token" in {
    val fx                          = fixture()
    def with401(auth: List[String]) =
      errOf(
        fx.handlers.rows("acme", "acme_lake", "main", "customer", req(auth = auth)).unsafeRunSync()
      )
    val superuser = with401(List(s"Bearer $SuperToken"))
    superuser shouldBe with401(List("Bearer qod_pat_garbage"))
    superuser._1 shouldBe StatusCode.Unauthorized
    List(
      Nil,
      List("Basic YWxpY2U6c2VjcmV0"),
      List(s"Bearer $Token", s"Bearer $Token"),
      List("Bearer eyJhbGciOiJIUzI1NiJ9.e30.sig")
    ).foreach(a => with401(a) shouldBe superuser)
    fx.calls shouldBe empty
  }

  it should "ignore ?access_token= entirely" in {
    val fx = fixture()
    val e  = errOf(
      fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req(s"access_token=$Token", auth = Nil))
        .unsafeRunSync()
    )
    e._1 shouldBe StatusCode.Unauthorized
  }

  // ---- tenant -----------------------------------------------------------------------------------

  "the tenant binding" should "answer another tenant's path and an unknown tenant with one 403" in {
    val fx      = fixture()
    val other   = errOf(fx.handlers.rows("globex", "globex_x", "main", "t", req()).unsafeRunSync())
    val unknown = errOf(fx.handlers.rows("nobody", "nobody_x", "main", "t", req()).unsafeRunSync())
    other shouldBe unknown
    (other._1, other._3.error) shouldBe (StatusCode.Forbidden, "forbidden")
    other._3.message shouldBe "your token is scoped to tenant 'acme'"
    val bob = errOf(
      fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req(auth = List(s"Bearer $OtherToken")))
        .unsafeRunSync()
    )
    bob._1 shouldBe StatusCode.Forbidden
    fx.calls shouldBe empty
  }

  // ---- identical 404s ---------------------------------------------------------------------------

  "a missing object and an ungranted one" should "get identical 404s after the same calls" in {
    val missing = fixture()
    val hidden  = fixture()
    val a       = errOf(rows(missing, "ghost"))
    val b       = errOf(rows(hidden, "hidden"))
    a shouldBe b
    (a._1, a._3.error) shouldBe (StatusCode.NotFound, "not_found")
    missing.calls.size shouldBe hidden.calls.size
    missing.calls.size shouldBe 1
    val d1 =
      errOf(missing.handlers.table("acme", "acme_lake", "main", "ghost", req()).unsafeRunSync())
    val d2 =
      errOf(hidden.handlers.table("acme", "acme_lake", "main", "hidden", req()).unsafeRunSync())
    d1 shouldBe d2
    d1 shouldBe a
  }

  it should "cover a missing database, one outside the databases axis and a branch" in {
    val scoped = fixture(TokenRestriction.Unrestricted.copy(databases = Some(Set("acme_lake"))))
    val out    = List(
      rows(scoped, "customer", db = "acme_nope"),
      rows(scoped, "customer", db = "acme_vault"),
      rows(fixture(), "customer", db = "acme_lake__br_0123abcd"),
      rows(fixture(), "customer", db = "acme_nope")
    ).map(errOf)
    out.distinct.size shouldBe 1
    out.head._1 shouldBe StatusCode.NotFound
    scoped.calls shouldBe empty
  }

  it should "cover a schema with nothing visible in it" in {
    val fx = fixture()
    val e  = errOf(fx.handlers.tables("acme", "acme_lake", "empty", req()).unsafeRunSync())
    e shouldBe errOf(rows(fixture(), "ghost"))
  }

  "a missing tag" should "get the plain 404, never echoing the tag" in {
    val e = errOf(rows(fixture(), "customer", "asOfTag=secret_release_tag"))
    (e._1, e._3.error) shouldBe (StatusCode.NotFound, "not_found")
    e._3.message should not include "secret_release_tag"
    e shouldBe errOf(rows(fixture(), "ghost"))
  }

  // ---- path segments ----------------------------------------------------------------------------

  "a schema or table segment that names nothing" should "404 before the executor sees anything" in {
    val fx      = fixture()
    val nothing = List("", "a\u0000b", "a\nb", "x" * 1025)
    val system  = List("information_schema", "pg_catalog", "PG_CATALOG")
    (nothing ++ system).foreach { seg =>
      withClue(seg) {
        errOf(
          fx.handlers.rows("acme", "acme_lake", seg, "customer", req()).unsafeRunSync()
        )._1 shouldBe
          StatusCode.NotFound
        errOf(fx.handlers.tables("acme", "acme_lake", seg, req()).unsafeRunSync())._1 shouldBe
          StatusCode.NotFound
      }
    }
    // The system names are never valid SCHEMA segments; as a table name they are ordinary.
    nothing.foreach { seg =>
      withClue(seg) {
        errOf(fx.handlers.rows("acme", "acme_lake", "main", seg, req()).unsafeRunSync())._1 shouldBe
          StatusCode.NotFound
      }
    }
    // The database segment keeps QoD's own name rule.
    List("..", "INFORMATION_SCHEMA", "order-items").foreach(db =>
      errOf(fx.handlers.schemas("acme", db, req()).unsafeRunSync())._1 shouldBe StatusCode.NotFound
    )
    fx.calls shouldBe empty
  }

  "a schema or table name outside QoD's own name rule" should "reach the executor quoted, so every listed object is readable" in
    List("order-items", "2024_sales", "a\"b", "a b", "ümlaut", "x" * 64).foreach { name =>
      withClue(name) {
        val fx = fixture()
        fx.handlers.rows("acme", "acme_lake", "main", name, req()).unsafeRunSync(): Unit
        fx.handlers.tables("acme", "acme_lake", name, req()).unsafeRunSync(): Unit
        val quoted = SqlLiterals.duckdbIdent(name)
        fx.calls.map(_.sql).count(_.contains(quoted)) shouldBe 1
        fx.calls.map(_.sql).count(_.contains(SqlLiterals.duckdbLiteral(name))) shouldBe 1
      }
    }

  // ---- limits -----------------------------------------------------------------------------------

  "the row cap" should "be the smallest of the server cap, the token's cap and limit" in {
    val cfg = baseCfg.copy(maxRows = 100, defaultLimit = 50)
    val fx  = fixture(TokenRestriction.Unrestricted.copy(maxRows = Some(20)), cfg, dataRows = 21)
    val out = okOf(rows(fx, "customer", "limit=50"))
    dataSql(fx) should endWith("LIMIT 21 OFFSET 0")
    json(out.body).asArray.map(_.size) shouldBe Some(20)
    header(out.headers, "X-QoD-Truncated") shouldBe Some("true")
    header(out.headers, "Content-Range") shouldBe Some("0-19/*")
  }

  it should "not flag truncation when the client's own limit cut the page" in {
    val fx  = fixture(dataRows = 11)
    val out = okOf(rows(fx, "customer", "limit=10&order=c_id&offset=5"))
    dataSql(fx) should endWith("LIMIT 11 OFFSET 5")
    header(out.headers, "X-QoD-Truncated") shouldBe None
    header(out.headers, "Content-Range") shouldBe Some("5-14/*")
  }

  it should "flag truncation when the default limit cut the page" in {
    val fx  = fixture(cfg = baseCfg.copy(defaultLimit = 5), dataRows = 6)
    val out = okOf(rows(fx, "customer"))
    dataSql(fx) should endWith("LIMIT 6 OFFSET 0")
    header(out.headers, "X-QoD-Truncated") shouldBe Some("true")
  }

  it should "answer an empty page with Content-Range */*" in {
    val out = okOf(rows(fixture(dataRows = 0), "customer"))
    out.body shouldBe "[]"
    header(out.headers, "Content-Range") shouldBe Some("*/*")
  }

  it should "cap the listings too, flagging a cut listing" in {
    val fx  = fixture(cfg = baseCfg.copy(maxRows = 1, defaultLimit = 1))
    val out = okOf(fx.handlers.schemas("acme", "acme_lake", req()).unsafeRunSync())
    json(out.body).asArray.map(_.size) shouldBe Some(1)
    header(out.headers, "X-QoD-Truncated") shouldBe Some("true")
  }

  "a page past the first" should "require an order" in {
    val fx = fixture()
    errOf(rows(fx, "customer", "offset=10"))._3.error shouldBe "order_required"
    fx.calls shouldBe empty
  }

  "time travel on a database that is not DuckLake" should "get invalid_kind after the probe" in
    List("acme_file", "acme_mem").foreach { db =>
      val fx = fixture()
      errOf(rows(fx, "customer", "asOf=3", db = db))._3.error shouldBe "invalid_kind"
      fx.calls.size shouldBe 1
      fx.calls.head.sql should endWith("LIMIT 0")
      fx.calls.head.sql should not include "AT ("
      // An object the caller cannot see is the 404, whatever the selector says.
      val hidden = fixture()
      errOf(rows(hidden, "hidden", "asOf=3", db = db))._1 shouldBe StatusCode.NotFound
      val plain = fixture()
      val out   = okOf(rows(plain, "customer", db = db))
      plain.calls.map(_.sql).foreach(_ should not include "AT (")
      header(out.headers, "X-QoD-Snapshot") shouldBe None
    }

  it should "qualify memory tables with the built-in memory catalog" in {
    val fx = fixture()
    okOf(rows(fx, "customer", db = "acme_mem"))
    fx.calls.head.sql shouldBe "SELECT * FROM \"memory\".\"main\".\"customer\" LIMIT 0"
  }

  "the default pool" should "be one the caller may use, not merely the first by name" in {
    // batch sorts first and alice may use it; carol holds a grant on sales only.
    def probedPool(token: String, user: RbacUser): String =
      val probed = new java.util.concurrent.atomic.AtomicReference[String]("")
      val h      = new RestEdgeHandlers(
        baseCfg,
        sup,
        Map(
          token -> PatPrincipal(
            user = user,
            patId = s"pat-$token",
            scope = SessionScope(superuser = false, manageableTenants = Set.empty),
            isAdmin = false,
            restriction = TokenRestriction.Unrestricted
          )
        ).get,
        (_, key, _) => IO.raiseError(new IllegalStateException(s"unexpected statement on $key")),
        (_, key, _) =>
          IO(probed.set(key.pool)) *> IO.pure(Left(RouterFailure.Unavailable("stop at the probe"))),
        (_, _) => reader,
        tags
      )
      h.rows("acme", "acme_lake", "main", "customer", req(auth = List(s"Bearer $token")))
        .unsafeRunSync()
      probed.get
    probedPool("qod_pat_a", RbacUser("u-pat-1", Some("acme"), "alice", "user")) shouldBe "batch"
    probedPool("qod_pat_c", RbacUser("u-pat-carol", Some("acme"), "carol", "user")) shouldBe
      "sales"
    // A user no pool admits gets the 404 of an ungranted object, before any statement.
    val dave = probedPool("qod_pat_d", RbacUser("u-pat-dave", Some("acme"), "dave", "user"))
    dave shouldBe ""
  }

  it should "follow the token's pools axis" in {
    val fx = fixture(TokenRestriction.Unrestricted.copy(pools = Some(Set("sales"))))
    okOf(rows(fx, "customer"))
    fx.calls.map(_.poolKey.pool).distinct shouldBe List("sales")
  }

  "the pool parameter" should "pick a named pool of the database and refuse any other" in {
    val fx = fixture()
    okOf(rows(fx, "customer", "pool=batch"))
    fx.calls.map(_.poolKey.pool).distinct shouldBe List("batch")
    errOf(rows(fx, "customer", "pool=fpool"))._1 shouldBe StatusCode.NotFound
    errOf(rows(fx, "customer", "pool=nope"))._1 shouldBe StatusCode.NotFound
  }

  it should "answer a pool outside the token's pools axis like a missing one, before any statement" in {
    val fx = fixture(TokenRestriction.Unrestricted.copy(pools = Some(Set("batch"))))
    val e  = errOf(rows(fx, "customer", "pool=sales"))
    (e._1, e._3.error) shouldBe (StatusCode.NotFound, "not_found")
    e shouldBe errOf(rows(fx, "customer", "pool=nope"))
    fx.calls shouldBe empty
  }

  // ---- reserved parameters that look like filters -----------------------------------------------

  "a filter-shaped reserved parameter" should "be reserved_column before any statement runs" in {
    for
      (table, q) <- List(
        "fmt_t"    -> "format=eq.csv",
        "pool_t"   -> "pool=eq.x",
        "limit_t"  -> "limit=eq.5",
        "customer" -> "format=eq.csv",
        "customer" -> "LIMIT=eq.5",
        "customer" -> "asoftag=not.eq.v"
      )
      db <- List("acme_lake", "acme_file")
    do
      val fx = fixture()
      withClue(s"$db $table $q") {
        val e = errOf(rows(fx, table, q, db = db))
        (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "reserved_column")
        fx.calls shouldBe empty
      }
  }

  it should "leave an order that is not filter-shaped an ordinary order" in {
    val fx = fixture()
    okOf(rows(fx, "customer", "order=c_id.desc"))
    dataSql(fx) should include("ORDER BY \"c_id\" DESC")
  }

  // ---- timeouts and resuming pools --------------------------------------------------------------

  "a statement past the timeout" should "get 504 and have its late result closed exactly once" in {
    val release = new CountDownLatch(1)
    val closes  = new AtomicInteger()
    // Shaped like the node call (QuackHttpClient): an uninterruptible wait for the node, then the
    // result handed over at a cancellation point. The edge never cancels it: the late result is
    // delivered after the wait gave up, and closed once.
    val slow: AtomicInteger => Responder = _ =>
      sql =>
        IO.uncancelable { poll =>
          IO.blocking(release.await(10, TimeUnit.SECONDS)) *> IO {
            QueryResult(TestArrow.oneRowReader(), () => closes.incrementAndGet(): Unit, "n", 1L)
          }.flatMap(qr =>
            poll(IO.pure[Either[RouterFailure, QueryResult]](Right(qr)))
              .onCancel(IO(qr.close()))
          )
        }
    val fx = fixture(respond = Some(slow), stmtTimeout = Some(200.millis))
    val e  = errOf(rows(fx, "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.GatewayTimeout, "statement_timeout")
    closes.get shouldBe 0
    release.countDown()
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while closes.get == 0 && System.nanoTime() < deadline do Thread.sleep(20)
    Thread.sleep(200)
    closes.get shouldBe 1
  }

  it should "take the token's stmtTimeoutMs when it is the smaller bound" in {
    val slow: AtomicInteger => Responder =
      _ => _ => IO.sleep(5.seconds) *> IO.pure(Left(RouterFailure.Internal("never")))
    val fx = fixture(
      TokenRestriction.Unrestricted.copy(stmtTimeoutMs = Some(150)),
      respond = Some(slow)
    )
    val start = System.nanoTime()
    errOf(rows(fx, "customer"))._1 shouldBe StatusCode.GatewayTimeout
    (System.nanoTime() - start).nanos should be < 3.seconds
  }

  "a page past the edge's page budget" should "get 503 edge_busy before its data statement" in {
    val budget = RestPageBudget.forHeap(1024L * 1024, 10L * 1024 * 1024, 1.minute)
    // Another request holds the whole budget.
    budget.reserve("other", 1.second).unsafeRunSync() shouldBe true
    val fx = fixture(pageBudget = budget, stmtTimeout = Some(100.millis))
    val e  = errOf(rows(fx, "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.ServiceUnavailable, "edge_busy")
    header(e._2, "Retry-After") shouldBe Some("5")
    fx.calls.map(_.sql.endsWith("LIMIT 0")) shouldBe List(true)
    // Given back, the next request is served and keeps only its body's share until written.
    budget.release("other").unsafeRunSync()
    okOf(rows(fx, "customer"))
    budget.holds("rid-0001") shouldBe true
    budget.release("rid-0001").unsafeRunSync()
  }

  it should "be given back at once when the data statement answers anything but a page" in {
    val budget = RestPageBudget.forHeap(1024L * 1024, 10L * 1024 * 1024, 1.minute)
    val failing: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 3)(sql)
        else IO.pure(Left(RouterFailure.Internal("node gone")))
    val e = errOf(rows(fixture(respond = Some(failing), pageBudget = budget), "customer"))
    e._3.error shouldBe "upstream_error"
    // An error body the server never pulls would otherwise hold the page: nothing gives it back.
    budget.holds("rid-0001") shouldBe false
  }

  "a page whose rows arrive past the statement bound" should "get 504 and give its reservation back" in {
    val budget = RestPageBudget.forHeap(1024L * 1024, 10L * 1024 * 1024, 1.minute)
    val loads  = new AtomicInteger()
    val closed = new AtomicInteger()
    // The node answers at once, then sends each batch 300 ms behind (a large sort, sparse
    // matches): ten batches, three seconds in all, past the half-second bound.
    val slow: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 3)(sql)
        else
          IO {
            val r = TestArrow.slowReader(
              "SELECT range::INTEGER AS c_id, 'e' AS c_email, 'X' AS c_region FROM range(10240)",
              300L,
              loads
            )
            Right(QueryResult(r, () => { closed.incrementAndGet(); r.close() }, "n-data", 1L))
          }
    val fx    = fixture(respond = Some(slow), stmtTimeout = Some(500.millis), pageBudget = budget)
    val start = System.nanoTime()
    val e     = errOf(rows(fx, "customer", "limit=20000"))
    (e._1, e._3.error) shouldBe (StatusCode.GatewayTimeout, "statement_timeout")
    // The encoding stopped at the bound rather than pulling the whole stream.
    (System.nanoTime() - start).nanos should be < 2.seconds
    loads.get should be < 10
    budget.holds("rid-0001") shouldBe false
    closed.get shouldBe 1
  }

  "a resuming pool" should "get 503 pool_resuming with Retry-After" in {
    val resuming: AtomicInteger => Responder =
      _ => _ => IO.pure(Left(RouterFailure.Unavailable("pool is resuming, retry shortly")))
    val e = errOf(rows(fixture(respond = Some(resuming)), "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.ServiceUnavailable, "pool_resuming")
    header(e._2, "Retry-After") shouldBe Some("5")
  }

  "an unavailable pool" should "get 503 pool_unavailable with Retry-After too" in {
    val gone: AtomicInteger => Responder =
      _ => _ => IO.pure(Left(RouterFailure.Unavailable("no node with role READONLY or DUAL")))
    val e = errOf(rows(fixture(respond = Some(gone)), "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.ServiceUnavailable, "pool_unavailable")
    header(e._2, "Retry-After") shouldBe Some("5")
  }

  "a pool that was cold when the request arrived" should "turn the edge's own timeout into 503 pool_resuming" in {
    val stuck: AtomicInteger => Responder =
      _ => _ => IO.sleep(5.seconds) *> IO.pure(Left(RouterFailure.Internal("never")))
    val fx = fixture(respond = Some(stuck), stmtTimeout = Some(150.millis))
    val e  = errOf(rows(fx, "customer", "pool=cpool", db = "acme_cold"))
    (e._1, e._3.error) shouldBe (StatusCode.ServiceUnavailable, "pool_resuming")
    header(e._2, "Retry-After") shouldBe Some("5")
    // The same wait on a warm pool is a statement timeout.
    errOf(
      rows(fixture(respond = Some(stuck), stmtTimeout = Some(150.millis)), "customer")
    )._1 shouldBe
      StatusCode.GatewayTimeout
  }

  /** A runtime whose clock runs `factor` times faster: every sleep and every timeout fires after
    * `delay / factor`, so two waits race as they would in real time, only sooner.
    */
  private def compressedRuntime(factor: Long): IORuntime =
    val clock = Executors.newSingleThreadScheduledExecutor { r =>
      val t = new Thread(r, "rest-spec-compressed-clock"); t.setDaemon(true); t
    }
    val scheduler = new Scheduler:
      def sleep(delay: FiniteDuration, task: Runnable): Runnable =
        val f = clock.schedule(task, math.max(1L, delay.toNanos / factor), TimeUnit.NANOSECONDS)
        () => { f.cancel(false); () }
      def nowMillis(): Long      = System.currentTimeMillis()
      def monotonicNanos(): Long = System.nanoTime()
    IORuntime.builder().setScheduler(scheduler, () => clock.shutdown()).build()

  "the shipped defaults" should "let a cold pool's resume end inside the edge's wait" in {
    val restDefaults = ConfigSource.default.at("quack-data-edge").loadOrThrow[RestEdgeConfig]
    val hold         =
      ConfigSource.default.at("quack-flightsql").loadOrThrow[FlightConfig].resumeHoldTimeoutSec
    RestEdgeConfig.validate(restDefaults.copy(enabled = true), hold) shouldBe Right(())
    val cfg     = restDefaults.copy(enabled = true)
    val runtime = compressedRuntime(100)
    try
      // The router's hold expires on a pool that never wakes: its retryable 503 must reach the
      // client rather than lose the race to the edge's own wait.
      val neverWakes: AtomicInteger => Responder = _ =>
        _ =>
          IO.sleep(hold.seconds) *>
            IO.pure(Left(RouterFailure.Unavailable("pool is resuming, retry shortly")))
      val t0 = System.nanoTime()
      val e  = errOf(
        fixture(cfg = cfg, respond = Some(neverWakes)).handlers
          .rows("acme", "acme_cold", "main", "customer", req("pool=cpool"))
          .unsafeRunSync()(using runtime)
      )
      (e._1, e._3.error) shouldBe (StatusCode.ServiceUnavailable, "pool_resuming")
      header(e._2, "Retry-After") shouldBe Some("5")
      (System.nanoTime() - t0).nanos should be < 20.seconds
      // The pool wakes one second before the hold ends and the probe then takes ten seconds:
      // past the old 60 s default, inside the shipped one, so the request is served.
      val first                                = new AtomicBoolean(true)
      val lateWake: AtomicInteger => Responder = closes =>
        sql =>
          val wake =
            if first.getAndSet(false) then IO.sleep((hold - 1).seconds + 10.seconds) else IO.unit
          wake *> defaultResponder(closes, 2)(sql)
      val ok = okOf(
        fixture(cfg = cfg, respond = Some(lateWake)).handlers
          .rows("acme", "acme_cold", "main", "customer", req("pool=cpool"))
          .unsafeRunSync()(using runtime)
      )
      json(ok.body).asArray.map(_.size) shouldBe Some(2)
    finally runtime.shutdown()
  }

  // ---- views ------------------------------------------------------------------------------------

  "a view" should "be read at the current state with no snapshot pin, header or caching" in {
    val fx  = fixture()
    val out = okOf(rows(fx, "v_customer"))
    fx.calls.map(_.sql).foreach(_ should not include "AT (")
    header(out.headers, "X-QoD-Snapshot") shouldBe None
    header(out.headers, "Cache-Control") shouldBe Some("private, no-cache")
    val detail = fixture()
    val d      =
      okOf(detail.handlers.table("acme", "acme_lake", "main", "v_customer", req()).unsafeRunSync())
    detail.calls.map(_.sql).foreach(_ should not include "AT (")
    header(d.headers, "X-QoD-Snapshot") shouldBe None
  }

  it should "be typed a view by the table detail, from a lookup on its name, not a capped listing" in {
    val fx = fixture(TokenRestriction.Unrestricted.copy(maxRows = Some(1)))
    val d  =
      okOf(fx.handlers.table("acme", "acme_lake", "main", "v_customer", req()).unsafeRunSync())
    json(d.body).hcursor.get[String]("type") shouldBe Right("view")
    fx.calls.map(_.sql).filter(_.contains("information_schema.tables")) shouldBe List(
      RestSql.tableType("acme_lake", "main", "v_customer")
    )
  }

  it should "answer asOf, asOfTag and asOfTs with invalid_selector after the probe" in {
    for q <- List("asOf=3", "asOfTag=v1", "asOfTs=2026-01-01T00:00:00Z") do
      withClue(q) {
        val fx = fixture()
        val e  = errOf(rows(fx, "v_customer", q))
        (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_selector")
        e._3.message shouldBe "time travel is not available on views"
        fx.calls.map(_.sql.endsWith("LIMIT 0")) shouldBe List(true)
        fx.calls.head.sql should not include "AT ("
        val detail = fixture()
        errOf(
          detail.handlers.table("acme", "acme_lake", "main", "v_customer", req(q)).unsafeRunSync()
        )._3.error shouldBe "invalid_selector"
      }
  }

  it should "leave tables their full time travel" in {
    val fx = fixture()
    header(okOf(rows(fx, "customer", "asOf=3")).headers, "X-QoD-Snapshot") shouldBe Some("3")
  }

  // ---- logs -------------------------------------------------------------------------------------

  private def capturingLogs[A](body: => A): (A, List[String]) =
    val (a, events) = capturingLevels(body)
    (a, events.map(_._2))

  /** Every line logged while `body` runs, with its level. */
  private def capturingLevels[A](body: => A): (A, List[(Level, String)]) =
    val logger   = LoggerFactory.getLogger(classOf[RestEdgeHandlers]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]
    appender.start()
    val before = logger.getLevel
    logger.setLevel(Level.ALL)
    logger.addAppender(appender)
    try
      val a = body
      (
        a,
        appender.list.asScala.toList.map(e =>
          (e.getLevel, e.getFormattedMessage + String.valueOf(e.getThrowableProxy))
        )
      )
    finally
      logger.detachAppender(appender)
      logger.setLevel(before)

  "the logs and bodies" should "never carry the token or a parameter value" in {
    val fx            = fixture()
    val (outs, lines) = capturingLogs {
      List(
        rows(fx, "customer", "c_email=bogus.secret@x.io"),
        rows(fx, "customer", "c_email=eq.secret@x.io&limit=secret"),
        rows(fx, "customer", "c_email=eq.secret@x.io")
      )
    }
    lines should not be empty
    val bodies = outs.map(_.fold(_._3.message, _.body))
    (lines ++ bodies.take(2)).foreach { l =>
      l should not include "secret"
      l should not include Token
    }
  }

  it should "sanitise hostile parameter names" in {
    val fx           = fixture()
    val (out, lines) = capturingLogs(rows(fx, "customer", "%01evil%0Aname=eq.1"))
    errOf(out)._3.message should include("?evil?name")
    lines.foreach(_ should not include "\n")
    lines.mkString should include("?evil?name")
  }

  // ---- upstream errors --------------------------------------------------------------------------

  "an upstream failure" should "get 502 with the request id and never the node's text" in {
    val secret = "password=hunter2 at node 10.0.0.7"
    List[AtomicInteger => Responder](
      _ => _ => IO.pure(Left(RouterFailure.Internal(secret))),
      _ => _ => IO.raiseError(new RuntimeException(secret))
    ).foreach { r =>
      val e = errOf(rows(fixture(respond = Some(r)), "customer"))
      (e._1, e._3.error) shouldBe (StatusCode.BadGateway, "upstream_error")
      e._3.message should include("rid-0001")
      e._3.message should not include "hunter2"
    }
  }

  it should "keep node and router text out of every line above DEBUG" in {
    val secret                               = "password=hunter2 at node 10.0.0.7"
    val denyData: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else IO.pure(Left(RouterFailure.AccessDenied(s"access denied: $secret")))
    val responders = List[AtomicInteger => Responder](
      _ => _ => IO.pure(Left(RouterFailure.Internal(secret))),
      _ => _ => IO.raiseError(new RuntimeException(secret)),
      _ => _ => IO.pure(Left(RouterFailure.Unavailable(secret))),
      denyData
    )
    responders.foreach { r =>
      val (_, lines)     = capturingLevels(rows(fixture(respond = Some(r)), "customer"))
      val (debug, above) = lines.partition(_._1 == Level.DEBUG)
      above.map(_._2).foreach(_ should not include "hunter2")
      above.map(_._2).exists(_.contains("rid-0001")) shouldBe true
      debug.map(_._2).exists(_.contains("hunter2")) shouldBe true
    }
  }

  it should "turn a denial of the data statement into acl_denied without its reason" in {
    val deny: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else IO.pure(Left(RouterFailure.AccessDenied("access denied: acme_lake.main.salary")))
    val e = errOf(rows(fixture(respond = Some(deny)), "customer"))
    (e._1, e._3.error) shouldBe (StatusCode.Forbidden, "acl_denied")
    e._3.message should not include "salary"
  }

  // ---- node refusals of the data statement -----------------------------------------------------

  "a data statement the node refuses as invalid" should "be a 400 invalid_filter when it carries filters, which the probe could not type" in {
    // A UUID column arrives as VARCHAR: a malformed value fails only at the node's cast.
    val invalid: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else IO.pure(Left(RouterFailure.BadRequest("Conversion Error: Could not convert string")))
    val e = errOf(rows(fixture(respond = Some(invalid)), "customer", "c_email=eq.not-a-uuid"))
    (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_filter")
    e._3.message should not include "not-a-uuid"
    // With no filter, the node's refusal is not the client's doing.
    errOf(rows(fixture(respond = Some(invalid)), "customer"))._1 shouldBe StatusCode.BadGateway
  }

  // ---- OIDC bearer ------------------------------------------------------------------------------

  private val Jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJkYXZlIn0.c2ln"

  private val dave = RestPrincipal(
    RbacUser("u-dave", Some("acme"), "dave", "user"),
    TokenRestriction.Unrestricted,
    patId = None,
    jwtRoles = Set("analyst"),
    jwtGroups = Set("finance", "analysts"),
    jwtClaims = Map("sub" -> "dave", "exp" -> "1")
  )

  "an OIDC bearer" should "run through the executor as its user, with the token's roles, groups and claims" in {
    val fx  = fixture(oidc = Map(("acme", Jwt) -> dave))
    val out = fx.handlers
      .rows("acme", "acme_lake", "main", "customer", req(auth = List(s"Bearer $Jwt")))
      .unsafeRunSync()
    okOf(out)
    fx.patLookups.get shouldBe 0 // the PAT store is never asked for a JWT
    fx.calls.map(_.caller).distinct.foreach { c =>
      c.identity shouldBe "dave"
      c.connectionId shouldBe "rest-oidc-u-dave"
      c.patId shouldBe None
      (c.source, c.edge) shouldBe ("rest-data", "rest-data")
      c.jwtRoles shouldBe Set("analyst")
      c.jwtGroups shouldBe Set("finance", "analysts")
      c.jwtClaims shouldBe Map("sub" -> "dave", "exp" -> "1")
      c.superuserAdmissible shouldBe false
      c.system shouldBe false
    }
    // Its probe runs unrecorded and its data statement recorded, as for a PAT.
    fx.calls.map(c => (c.sql.endsWith("LIMIT 0"), c.recorded)) shouldBe
      List((true, false), (false, true))
  }

  it should "reach a pool only through the groups its token names" in {
    // Without the token's group, dave may use no pool of the database: the pick admits none.
    val bare = dave.copy(jwtRoles = Set.empty, jwtGroups = Set.empty)
    val fx   = fixture(oidc = Map(("acme", Jwt) -> bare))
    val e    = errOf(
      fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req(auth = List(s"Bearer $Jwt")))
        .unsafeRunSync()
    )
    e._1 shouldBe StatusCode.NotFound
    fx.calls shouldBe empty
  }

  it should "answer the PAT's 401 when the path tenant's resolver does not verify it" in {
    // Verified for acme only: the same token on globex's path is not.
    val fx = fixture(oidc = Map(("acme", Jwt) -> dave))
    val e  = errOf(
      fx.handlers
        .rows("globex", "globex_lake", "main", "customer", req(auth = List(s"Bearer $Jwt")))
        .unsafeRunSync()
    )
    val garbage = errOf(
      fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req(auth = List("Bearer qod_pat_nope")))
        .unsafeRunSync()
    )
    (e._1, e._3.error) shouldBe (StatusCode.Unauthorized, "unauthorized")
    e._3 shouldBe garbage._3
    fx.calls shouldBe empty
  }

  // ---- Arrow IPC, streamed ----------------------------------------------------------------------

  private def streamedOf(ok: RestOk): RestBody.Streamed = ok.content match
    case s: RestBody.Streamed => s
    case other                => fail(s"expected a streamed body, got $other")

  private def drain(s: RestBody.Streamed): Array[Byte] =
    s.bytes.compile.to(Array).unsafeRunSync()

  private def trailersOf(s: RestBody.Streamed): List[(String, String)] =
    s.trailers.unsafeRunSync().map(h => h.name -> h.value)

  private def arrowIds(bytes: Array[Byte]): Vector[Int] =
    val r = new org.apache.arrow.vector.ipc.ArrowStreamReader(
      new java.io.ByteArrayInputStream(bytes),
      TestArrow.sharedAllocator
    )
    try
      val out = Vector.newBuilder[Int]
      while r.loadNextBatch() do
        val v =
          r.getVectorSchemaRoot.getVector("c_id").asInstanceOf[org.apache.arrow.vector.IntVector]
        (0 until r.getVectorSchemaRoot.getRowCount).foreach(i => out += v.get(i))
      out.result()
    finally r.close()

  /** The Arrow body length of each batch the default data statement of `n` rows arrives in. */
  private def batchBytes(n: Int): List[Long] =
    val r = TestArrow.readerFor(
      s"SELECT range::INTEGER AS c_id, 'e' || range AS c_email, 'X' AS c_region FROM range($n)"
    )
    try
      Iterator
        .continually(r.loadNextBatch())
        .takeWhile(identity)
        .map { _ =>
          val b = new VectorUnloader(r.getVectorSchemaRoot).getRecordBatch
          try b.computeBodyLength()
          finally b.close()
        }
        .toList
    finally r.close()

  private def awaitClosed(fx: Fixture, n: Int): Unit =
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while fx.closes.get < n && System.nanoTime() < deadline do Thread.sleep(5)
    fx.closes.get shouldBe n

  private def millisSince(t0: Long): Long = (System.nanoTime() - t0) / 1000000

  private def budget(): RestPageBudget =
    RestPageBudget.forHeap(1024L * 1024, 64L * 1024 * 1024, 1.hour)

  "format=arrow" should "stream the rows as Arrow IPC, the paging headers as trailers" in {
    val pages = budget()
    val fx    = fixture(dataRows = 3, pageBudget = pages)
    val ok    = okOf(rows(fx, "customer", "format=arrow"))
    header(ok.headers, "Content-Type") shouldBe Some("application/vnd.apache.arrow.stream")
    header(ok.headers, "Trailer") shouldBe Some("X-QoD-Content-Range, X-QoD-Truncated")
    header(ok.headers, "X-QoD-Snapshot") shouldBe Some("7")
    header(ok.headers, "Content-Range") shouldBe None
    header(ok.headers, "Content-Length") shouldBe None
    // Up front, for the clients and proxies that drop trailers: the default limit here.
    header(ok.headers, "X-QoD-Limit") shouldBe Some("1000")
    val s = streamedOf(ok)
    // The data result stays open, and the page counted, until the body has been read; the routes
    // give the page back once it has been written.
    fx.closes.get shouldBe 1
    pages.holds("rid-0001") shouldBe true
    arrowIds(drain(s)) shouldBe Vector(0, 1, 2)
    fx.closes.get shouldBe 2
    trailersOf(s) shouldBe List("X-QoD-Content-Range" -> "0-2/*")
    pages.release("rid-0001").unsafeRunSync()
  }

  it should "be negotiated from Accept on /rows, and refused on the documents" in {
    val fx     = fixture()
    val arrow  = Some("application/vnd.apache.arrow.stream")
    val viaAcc = fx.handlers
      .rows("acme", "acme_lake", "main", "customer", req(accept = arrow))
      .unsafeRunSync()
    header(okOf(viaAcc).headers, "Content-Type") shouldBe arrow
    drain(streamedOf(okOf(viaAcc)))
    val listing = fx.handlers.schemas("acme", "acme_lake", req(accept = arrow)).unsafeRunSync()
    (errOf(listing)._1, errOf(listing)._3.error) shouldBe (
      StatusCode.NotAcceptable,
      "unsupported_format"
    )
    val detail = fx.handlers
      .table("acme", "acme_lake", "main", "customer", req("format=arrow"))
      .unsafeRunSync()
    errOf(detail)._3.error shouldBe "unsupported_format"
    errOf(detail)._3.message should include("arrow")
  }

  it should "cut at the server cap by slicing and say so in a trailer" in {
    val fx  = fixture(cfg = baseCfg.copy(maxRows = 20, defaultLimit = 20), dataRows = 50)
    val cut = okOf(rows(fx, "customer", "format=arrow&limit=30"))
    // The effective limit, min(limit, maxRows): a page holding that many rows may continue.
    header(cut.headers, "X-QoD-Limit") shouldBe Some("20")
    // The statement fetches one row past it, to tell a cut page from a whole one.
    dataSql(fx) should include("LIMIT 21 ")
    val s = streamedOf(cut)
    arrowIds(drain(s)) shouldBe (0 until 20).toVector
    trailersOf(s) shouldBe List("X-QoD-Content-Range" -> "0-19/*", "X-QoD-Truncated" -> "true")
    // The client's own limit is not a truncation.
    val ownOk = okOf(rows(fx, "customer", "format=arrow&limit=5"))
    header(ownOk.headers, "X-QoD-Limit") shouldBe Some("5")
    val own = streamedOf(ownOk)
    arrowIds(drain(own)).size shouldBe 5
    trailersOf(own).map(_._1) shouldBe List("X-QoD-Content-Range")
  }

  it should "abort the stream at the byte cap with rows left, never end it as a whole page" in {
    // 3000 rows in batches of 1024: a cap the first two batches reach, each one fitting under it.
    val sizes = batchBytes(3000)
    sizes.size shouldBe 3
    val cap = sizes(0) + sizes(1) - 1
    val fx  = fixture(cfg = baseCfg.copy(maxResponseBytes = cap), dataRows = 3000)
    val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000&order=c_id")))
    val out = ListBuffer.empty[Byte]
    val end = s.bytes.chunks.evalMap(c => IO(out ++= c.toList)).compile.drain.attempt
    end.unsafeRunSync().left.toOption.get shouldBe a[CappedArrowReader.ByteCapReached]
    // Two batches went out; the connection then drops instead of ending the body.
    arrowIds(out.toArray) shouldBe (0 until 2048).toVector
    fx.closes.get shouldBe 2
  }

  it should "answer 400 on limit when the first batch alone is past the byte cap" in {
    val pages = budget()
    val cap   = batchBytes(3000).head - 1
    val fx    =
      fixture(cfg = baseCfg.copy(maxResponseBytes = cap), dataRows = 3000, pageBudget = pages)
    val e = errOf(rows(fx, "customer", "format=arrow&limit=3000&order=c_id"))
    (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_parameter")
    e._3.message should include("limit")
    fx.closes.get shouldBe 2
    pages.holds("rid-0001") shouldBe false
  }

  it should "end cleanly when the page fits under the byte cap" in {
    val fx = fixture(cfg = baseCfg.copy(maxResponseBytes = batchBytes(3000).head), dataRows = 1000)
    val s  = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=1000&order=c_id")))
    arrowIds(drain(s)) shouldBe (0 until 1000).toVector
    trailersOf(s).map(_._1) shouldBe List("X-QoD-Content-Range")
  }

  it should "abort a body still running at maxStreamSec and release its result" in {
    val fx = fixture(cfg = baseCfg.copy(maxStreamSec = 1), dataRows = 3000)
    val s  = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000")))
    // A slow reader: 600 ms per chunk, so the body cannot finish within the second.
    val slow = s.bytes.chunks.evalMap(_ => IO.sleep(600.millis)).compile.drain.attempt
    slow.unsafeRunSync().left.toOption.get shouldBe a[java.util.concurrent.TimeoutException]
    fx.closes.get shouldBe 2
  }

  it should "read a view at the current state, unpinned and uncached, and refuse asOf on it" in {
    val fx = fixture()
    val ok = okOf(rows(fx, "v_customer", "format=arrow"))
    drain(streamedOf(ok))
    fx.calls.map(_.sql).foreach(_ should not include "AT (")
    header(ok.headers, "X-QoD-Snapshot") shouldBe None
    header(ok.headers, "Cache-Control") shouldBe Some("private, no-cache")
    val e = errOf(rows(fixture(), "v_customer", "format=arrow&asOf=3"))
    (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_selector")
  }

  it should "answer a resuming or cold pool with the same 503s and Retry-After as JSON" in {
    val resuming: AtomicInteger => Responder =
      _ => _ => IO.pure(Left(RouterFailure.Unavailable("pool is resuming, retry shortly")))
    val e = errOf(rows(fixture(respond = Some(resuming)), "customer", "format=arrow"))
    (e._1, e._3.error, header(e._2, "Retry-After")) shouldBe
      (StatusCode.ServiceUnavailable, "pool_resuming", Some("5"))
    val stuck: AtomicInteger => Responder =
      _ => _ => IO.sleep(5.seconds) *> IO.pure(Left(RouterFailure.Internal("never")))
    val fx   = fixture(respond = Some(stuck), stmtTimeout = Some(150.millis))
    val cold = errOf(rows(fx, "customer", "pool=cpool&format=arrow", db = "acme_cold"))
    (cold._1, cold._3.error, header(cold._2, "Retry-After")) shouldBe
      (StatusCode.ServiceUnavailable, "pool_resuming", Some("5"))
  }

  it should "answer an ordinary 502 when the first batch fails, and close the result" in {
    val pages = budget()
    val fx    = fixture(respond = Some(failing(afterBatches = 0)), pageBudget = pages)
    val e     = errOf(rows(fx, "customer", "format=arrow"))
    (e._1, e._3.error) shouldBe (StatusCode.BadGateway, "upstream_error")
    fx.closes.get shouldBe 2
    // An error answer holds no page.
    pages.holds("rid-0001") shouldBe false
  }

  it should "fail the stream after the first byte, and still close the result once" in {
    val fx = fixture(respond = Some(failing(afterBatches = 1)))
    // A limit past the first batch, so the stream reads the failing second one.
    val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=2500")))
    val out = s.bytes.compile.drain.attempt.unsafeRunSync()
    out.left.toOption.get shouldBe a[java.io.IOException]
    fx.closes.get shouldBe 2
  }

  it should "release a body that is never read at maxStreamSec" in {
    val fx        = fixture(cfg = baseCfg.copy(maxStreamSec = 1))
    val s         = streamedOf(okOf(rows(fx, "customer", "format=arrow")))
    val unstarted = new AtomicInteger()
    s.unstarted.onRelease(IO(unstarted.incrementAndGet()).void).unsafeRunSync()
    awaitClosed(fx, 2)
    // The hook a never-started body fires, once.
    val until = System.nanoTime() + 5.seconds.toNanos
    while unstarted.get == 0 && System.nanoTime() < until do Thread.sleep(5)
    unstarted.get shouldBe 1
    // Too late to read: the stream fails rather than touch a released result.
    s.bytes.compile.drain.attempt.unsafeRunSync().isLeft shouldBe true
    fx.closes.get shouldBe 2
  }

  it should "keep a body that is not started yet for 30 s, however short the token's timeout" in {
    val fx = fixture(stmtTimeout = Some(500.millis))
    drain(streamedOf(okOf(rows(fx, "customer", "format=arrow")))) // warm
    val s = streamedOf(okOf(rows(fx, "customer", "format=arrow")))
    // Ember may take a moment to write the head; a short statement timeout is no reason to drop it.
    Thread.sleep(1200)
    fx.closes.get shouldBe 3
    arrowIds(drain(s)) shouldBe Vector(0, 1, 2)
    fx.closes.get shouldBe 4
  }

  it should "release the result when cancelled while it reads the first batch" in {
    val reading                            = new CountDownLatch(1)
    val gate                               = new CountDownLatch(1)
    val stream: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else
          IO {
            val inner  = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3)")
            val reader = new GatedReader(inner, reading, gate)
            Right(
              QueryResult(reader, () => { closes.incrementAndGet(); reader.close() }, "n-data", 1L)
            )
          }
    val pages = budget()
    val fx    = fixture(respond = Some(stream), pageBudget = pages)
    val fiber = fx.handlers
      .rows("acme", "acme_lake", "main", "customer", req("format=arrow"))
      .start
      .unsafeRunSync()
    reading.await(5, TimeUnit.SECONDS) shouldBe true
    val cancel = fiber.cancel.start.unsafeRunSync()
    Thread.sleep(50)
    gate.countDown()
    cancel.joinWithNever.unsafeRunSync()
    awaitClosed(fx, 2) // probe and data, each exactly once
    pages.holds("rid-0001") shouldBe false
  }

  /** A reader whose every read waits on `gate`, after counting `reading` down. */
  private final class GatedReader(inner: ArrowReader, reading: CountDownLatch, gate: CountDownLatch)
      extends ArrowReader(TestArrow.sharedAllocator):
    override def loadNextBatch(): Boolean =
      reading.countDown()
      gate.await(10, TimeUnit.SECONDS)
      val more = inner.loadNextBatch()
      if more then
        val batch = new VectorUnloader(inner.getVectorSchemaRoot).getRecordBatch
        try loadRecordBatch(batch)
        finally batch.close()
      more
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit = inner.close()
    override protected def readSchema(): Schema    = inner.getVectorSchemaRoot.getSchema

  /** Data answers 3000 rows in batches of 1024 whose batch `afterBatches + 1` fails. */
  private def failing(afterBatches: Int): AtomicInteger => Responder = closes =>
    sql =>
      if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
      else
        IO {
          val inner  = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3000)")
          val reader = new FailingReader(inner, afterBatches)
          Right(
            QueryResult(reader, () => { closes.incrementAndGet(); reader.close() }, "n-data", 1L)
          )
        }

  private final class FailingReader(inner: ArrowReader, afterBatches: Int)
      extends ArrowReader(TestArrow.sharedAllocator):
    private var served                    = 0
    override def loadNextBatch(): Boolean =
      if served >= afterBatches then throw new java.io.IOException("node connection reset")
      served += 1
      val more = inner.loadNextBatch()
      if more then
        val batch = new VectorUnloader(inner.getVectorSchemaRoot).getRecordBatch
        try loadRecordBatch(batch)
        finally batch.close()
      more
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit = inner.close()
    override protected def readSchema(): Schema    = inner.getVectorSchemaRoot.getSchema

  // ---- a stalled node ---------------------------------------------------------------------------

  /** What ends a stalled node read early: closing the result (a blocking socket read, deaf to
    * interrupts), or interrupting the reading thread (the JDK HTTP client).
    */
  private enum Unblock:
    case OnClose, OnInterrupt

  /** Data: 3000 rows in batches of 1024, every batch from `stallFrom` on blocking `stallMs` first,
    * as a node that stops sending.
    */
  private def stalledRows(stallFrom: Int, stallMs: Long, unblock: Unblock) =
    (closes: AtomicInteger) =>
      (sql: String) =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else
          IO {
            val inner  = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3000)")
            val reader = new StalledReader(inner, stallFrom, stallMs, unblock)
            Right(
              QueryResult(reader, () => { closes.incrementAndGet(); reader.close() }, "n-data", 1L)
            )
          }

  private final class StalledReader(inner: ArrowReader, stallFrom: Int, stallMs: Long, by: Unblock)
      extends ArrowReader(TestArrow.sharedAllocator):
    private val closed                    = new CountDownLatch(1)
    @volatile private var served          = 0
    override def loadNextBatch(): Boolean =
      if served >= stallFrom then stall()
      served += 1
      val more = inner.loadNextBatch()
      if more then
        val batch = new VectorUnloader(inner.getVectorSchemaRoot).getRecordBatch
        try loadRecordBatch(batch)
        finally batch.close()
      more
    private def stall(): Unit = by match
      case Unblock.OnInterrupt => Thread.sleep(stallMs)
      case Unblock.OnClose     =>
        val until = System.nanoTime() + stallMs * 1000000L
        var done  = false
        while !done do
          try done = closed.await(until - System.nanoTime(), TimeUnit.NANOSECONDS)
          catch case _: InterruptedException => () // deaf to interrupts, like a socket read
          done = done || System.nanoTime() >= until
        if closed.getCount == 0 then throw new java.io.IOException("node connection closed")
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit =
      closed.countDown()
      inner.close()
    override protected def readSchema(): Schema = inner.getVectorSchemaRoot.getSchema

  "a stalled node" should "not hold an Arrow stream past maxStreamSec, whatever ends its read" in
    Unblock.values.foreach { unblock =>
      val fx = fixture(
        cfg = baseCfg.copy(maxStreamSec = 1),
        respond = Some(stalledRows(stallFrom = 1, stallMs = 8000, unblock))
      )
      val t0  = System.nanoTime()
      val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000")))
      val out = s.bytes.compile.drain.attempt.unsafeRunSync()
      val ms  = millisSince(t0)
      info(s"$unblock: the stream ended after $ms ms")
      out.left.toOption.get shouldBe a[java.util.concurrent.TimeoutException]
      ms should be < 2500L
      fx.closes.get shouldBe 2
    }

  it should "answer 504 at maxStreamSec when the first Arrow batch never comes" in
    Unblock.values.foreach { unblock =>
      val pages = budget()
      val fx    = fixture(
        cfg = baseCfg.copy(maxStreamSec = 1),
        respond = Some(stalledRows(stallFrom = 0, stallMs = 8000, unblock)),
        pageBudget = pages
      )
      val t0 = System.nanoTime()
      val e  = errOf(rows(fx, "customer", "format=arrow&limit=3000"))
      val ms = millisSince(t0)
      info(s"$unblock: answered after $ms ms")
      (e._1, e._3.error) shouldBe (StatusCode.GatewayTimeout, "statement_timeout")
      ms should be < 2500L
      awaitClosed(fx, 2)
      pages.holds("rid-0001") shouldBe false
    }

  it should "free a request cancelled while its encoder opens, within about a second" in
    Unblock.values.foreach { unblock =>
      val pages = budget()
      val fx    = fixture(
        respond = Some(stalledRows(stallFrom = 0, stallMs = 8000, unblock)),
        pageBudget = pages
      )
      val fiber = fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req("format=arrow&limit=3000"))
        .start
        .unsafeRunSync()
      Thread.sleep(700)
      val t0 = System.nanoTime()
      fiber.cancel.unsafeRunSync()
      val ms = millisSince(t0)
      info(s"$unblock: the cancel returned after $ms ms")
      ms should be < 2000L
      awaitClosed(fx, 2)
      pages.holds("rid-0001") shouldBe false
    }

  // ---- Parquet, streamed ------------------------------------------------------------------------

  /** The writers' private pipe directories present right now. */
  private def parquetDirs(): Set[String] =
    val tmp = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"))
    val all = java.nio.file.Files.list(tmp)
    try
      all.iterator.asScala
        .map(_.getFileName.toString)
        .filter(_.startsWith("qod-rest-parquet-"))
        .toSet
    finally all.close()

  private def awaitDirs(expected: Set[String]): Unit =
    val until = System.nanoTime() + 5.seconds.toNanos
    while parquetDirs() != expected && System.nanoTime() < until do Thread.sleep(5)
    parquetDirs() shouldBe expected

  private def parquetAs(fx: Fixture, token: String) =
    fx.handlers
      .rows("acme", "acme_lake", "main", "customer", req("format=parquet", List(s"Bearer $token")))
      .unsafeRunSync()

  private def assumeParquet(): Unit =
    assume(RestParquetWriter.available, "no POSIX named pipes on this host")

  "format=parquet" should "stream a Parquet file of the rows, the paging headers as trailers" in {
    assumeParquet()
    val fx = fixture(cfg = baseCfg.copy(maxRows = 20, defaultLimit = 20), dataRows = 50)
    val ok = okOf(rows(fx, "customer", "format=parquet"))
    header(ok.headers, "Content-Type") shouldBe Some("application/vnd.apache.parquet")
    header(ok.headers, "Trailer") shouldBe Some("X-QoD-Content-Range, X-QoD-Truncated")
    header(ok.headers, "X-QoD-Limit") shouldBe Some("20")
    val s     = streamedOf(ok)
    val bytes = drain(s)
    new String(bytes.take(4), "US-ASCII") shouldBe "PAR1"
    new String(bytes.takeRight(4), "US-ASCII") shouldBe "PAR1"
    trailersOf(s) shouldBe List("X-QoD-Content-Range" -> "0-19/*", "X-QoD-Truncated" -> "true")
    fx.closes.get shouldBe 2
  }

  it should "keep of the page budget what a Parquet body holds on the heap, not an Arrow page's share" in {
    assumeParquet()
    val pages = budget() // a page reserves twice 1 MiB
    val fx    = fixture(dataRows = 50, pageBudget = pages)
    val ok    = okOf(rows(fx, "customer", "format=parquet"))
    // The rows are written off-heap by the in-process DuckDB; the body holds its pipe chunks.
    pages.heldKiB("rid-0001") shouldBe Some(RestParquetWriter.HeapBytes / 1024)
    drain(streamedOf(ok))
    pages.release("rid-0001").unsafeRunSync()
  }

  it should "answer 400 when the byte cap is reached before the first byte" in {
    assumeParquet()
    // 3000 rows in batches of 1024: the first batch alone is past the cap.
    val pages = budget()
    val fx    = fixture(
      cfg = baseCfg.copy(maxResponseBytes = batchBytes(3000).head - 1),
      dataRows = 3000,
      pageBudget = pages
    )
    val e = errOf(rows(fx, "customer", "format=parquet&limit=3000&order=c_id"))
    (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_parameter")
    e._3.message should include("limit")
    fx.closes.get shouldBe 2
    pages.holds("rid-0001") shouldBe false
  }

  it should "abort at the byte cap with rows left, never sending a whole file" in {
    assumeParquet()
    // About 20 bytes a row: a 600 KiB cap falls past the first 16384-row group.
    val fx = fixture(
      cfg = baseCfg.copy(maxResponseBytes = 600L * 1024, maxRows = 100000),
      dataRows = 50000
    )
    val s    = streamedOf(okOf(rows(fx, "customer", "format=parquet&limit=50000&order=c_id")))
    val sent = ListBuffer.empty[Byte]
    val out  = s.bytes.chunks.evalMap(c => IO(sent ++= c.toList)).compile.drain.attempt
    out.unsafeRunSync().isLeft shouldBe true
    // No footer: what went out is not a Parquet file.
    new String(sent.takeRight(4).toArray, "US-ASCII") should not be "PAR1"
    fx.closes.get shouldBe 2
  }

  it should "answer 429 past maxConcurrentParquet, and free the slot with the body" in {
    assumeParquet()
    val fx    = fixture(cfg = baseCfg.copy(maxConcurrentParquet = 1))
    val first = streamedOf(okOf(rows(fx, "customer", "format=parquet")))
    val e     = errOf(parquetAs(fx, CarolToken))
    (e._1, e._3.error, header(e._2, "Retry-After")) shouldBe
      (StatusCode.TooManyRequests, "too_many_requests", Some("1"))
    // Refused before its data statement: only its probe ran, and was closed; the first body's
    // data result is still open.
    fx.closes.get shouldBe 2
    fx.calls.count(c => !c.sql.endsWith("LIMIT 0")) shouldBe 1
    // Other formats are not bounded by it.
    drain(streamedOf(okOf(rows(fx, "customer", "format=arrow"))))
    drain(first)
    drain(streamedOf(okOf(rows(fx, "customer", "format=parquet"))))
  }

  it should "admit one Parquet body per user, whatever their tokens, beside other users' bodies" in {
    assumeParquet()
    val fx    = fixture(cfg = baseCfg.copy(maxConcurrentParquet = 2))
    val first = streamedOf(okOf(parquetAs(fx, Token)))
    val e     = errOf(parquetAs(fx, Token2))
    (e._1, e._3.error, header(e._2, "Retry-After")) shouldBe
      (StatusCode.TooManyRequests, "too_many_requests", Some("1"))
    drain(streamedOf(okOf(parquetAs(fx, CarolToken))))
    drain(first)
    drain(streamedOf(okOf(parquetAs(fx, Token2))))
  }

  it should "hold no Parquet slot while the probe (or the resume behind it) is running" in {
    assumeParquet()
    val gate                                  = new CountDownLatch(1)
    val arrived                               = new CountDownLatch(1)
    val firstProbe                            = new AtomicBoolean(true)
    val probeHeld: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") && firstProbe.getAndSet(false) then
          IO(arrived.countDown()) *> IO.blocking(gate.await(10, TimeUnit.SECONDS)) *>
            defaultResponder(closes, 3)(sql)
        else defaultResponder(closes, 3)(sql)
    val fx    = fixture(cfg = baseCfg.copy(maxConcurrentParquet = 1), respond = Some(probeHeld))
    val alice = IO(parquetAs(fx, Token)).start.unsafeRunSync()
    arrived.await(5, TimeUnit.SECONDS) shouldBe true
    // The edge's only Parquet slot is free while alice's probe waits.
    drain(streamedOf(okOf(parquetAs(fx, CarolToken))))
    gate.countDown()
    drain(streamedOf(okOf(alice.joinWithNever.unsafeRunSync())))
  }

  it should "read a view at the current state, unpinned and uncached, and refuse asOf on it" in {
    assumeParquet()
    val fx = fixture()
    val ok = okOf(rows(fx, "v_customer", "format=parquet"))
    drain(streamedOf(ok))
    fx.calls.map(_.sql).foreach(_ should not include "AT (")
    header(ok.headers, "X-QoD-Snapshot") shouldBe None
    header(ok.headers, "Cache-Control") shouldBe Some("private, no-cache")
    val e = errOf(rows(fixture(), "v_customer", "format=parquet&asOfTag=v1"))
    (e._1, e._3.error) shouldBe (StatusCode.BadRequest, "invalid_selector")
  }

  it should "answer a resuming pool with the same 503 and Retry-After as JSON" in {
    val resuming: AtomicInteger => Responder =
      _ => _ => IO.pure(Left(RouterFailure.Unavailable("pool is resuming, retry shortly")))
    val e = errOf(rows(fixture(respond = Some(resuming)), "customer", "format=parquet"))
    (e._1, e._3.error, header(e._2, "Retry-After")) shouldBe
      (StatusCode.ServiceUnavailable, "pool_resuming", Some("5"))
  }

  it should "be a 406 on a host that cannot stream it" in {
    val fx = fixture(parquet = false)
    errOf(rows(fx, "customer", "format=parquet"))._3.error shouldBe "unsupported_format"
    val viaAccept = fx.handlers
      .rows(
        "acme",
        "acme_lake",
        "main",
        "customer",
        req(accept = Some("application/vnd.apache.parquet"))
      )
      .unsafeRunSync()
    errOf(viaAccept)._1 shouldBe StatusCode.NotAcceptable
    fx.calls shouldBe empty
  }

  it should "release the result, the writer and the slot when cancelled while it reads the first batch" in {
    assumeParquet()
    val before                             = parquetDirs()
    val reading                            = new CountDownLatch(1)
    val gate                               = new CountDownLatch(1)
    val stream: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else
          IO {
            val inner  = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3)")
            val reader = new GatedReader(inner, reading, gate)
            Right(
              QueryResult(reader, () => { closes.incrementAndGet(); reader.close() }, "n-data", 1L)
            )
          }
    val fx = fixture(
      cfg = baseCfg.copy(maxConcurrentParquet = 1),
      respond = Some(stream)
    )
    val fiber = fx.handlers
      .rows("acme", "acme_lake", "main", "customer", req("format=parquet"))
      .start
      .unsafeRunSync()
    reading.await(5, TimeUnit.SECONDS) shouldBe true
    val cancel = fiber.cancel.start.unsafeRunSync()
    Thread.sleep(50)
    gate.countDown()
    cancel.joinWithNever.unsafeRunSync()
    awaitClosed(fx, 2)
    awaitDirs(before)
    // The edge's only slot is free again.
    drain(streamedOf(okOf(parquetAs(fx, CarolToken))))
  }

  it should "free a request cancelled while its writer opens, within about a second" in {
    assumeParquet()
    // Parquet waits for its first bytes, which need a whole row group: the node stalls on the
    // second batch.
    Unblock.values.foreach { unblock =>
      val before = parquetDirs()
      val fx     = fixture(respond = Some(stalledRows(stallFrom = 1, stallMs = 8000, unblock)))
      val fiber  = fx.handlers
        .rows("acme", "acme_lake", "main", "customer", req("format=parquet&limit=3000"))
        .start
        .unsafeRunSync()
      Thread.sleep(700)
      val t0 = System.nanoTime()
      fiber.cancel.unsafeRunSync()
      val ms = millisSince(t0)
      info(s"$unblock: the cancel returned after $ms ms")
      ms should be < 2000L
      awaitClosed(fx, 2)
      awaitDirs(before)
    }
  }

  it should "not hold a Parquet request past maxStreamSec" in {
    assumeParquet()
    Unblock.values.foreach { unblock =>
      val before = parquetDirs()
      val fx     = fixture(
        cfg = baseCfg.copy(maxStreamSec = 1),
        respond = Some(stalledRows(stallFrom = 1, stallMs = 8000, unblock))
      )
      val t0 = System.nanoTime()
      // DuckDB writes nothing before its first row group, which needs the stalled batches: the
      // deadline falls while the writer opens.
      val e  = errOf(rows(fx, "customer", "format=parquet&limit=3000"))
      val ms = millisSince(t0)
      info(s"$unblock: answered after $ms ms")
      (e._1, e._3.error) shouldBe (StatusCode.GatewayTimeout, "statement_timeout")
      ms should be < 2500L
      awaitClosed(fx, 2)
      awaitDirs(before)
    }
  }

  it should "not hold a started Parquet stream past maxStreamSec" in {
    assumeParquet()
    // Two rows of 4 MB per row group, so the first bytes go out before the node stalls.
    val wide = (closes: AtomicInteger) =>
      (sql: String) =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else
          IO {
            val inner = TestArrow.readerFor(
              "SELECT range::INTEGER AS c_id, repeat('x', 4000000) AS c_email FROM range(4)"
            )
            val reader = new StalledReader(inner, 1, 8000, Unblock.OnClose)
            Right(
              QueryResult(reader, () => { closes.incrementAndGet(); reader.close() }, "n-data", 1L)
            )
          }
    val before = parquetDirs()
    val fx     = fixture(
      cfg = baseCfg.copy(maxStreamSec = 2, maxResponseBytes = 1L << 30),
      respond = Some(wide)
    )
    val t0  = System.nanoTime()
    val s   = streamedOf(okOf(rows(fx, "customer", "format=parquet&limit=4")))
    val out = s.bytes.compile.drain.attempt.unsafeRunSync()
    val ms  = millisSince(t0)
    info(s"the stream ended after $ms ms")
    out.left.toOption.get shouldBe a[java.util.concurrent.TimeoutException]
    ms should be < 3500L
    fx.closes.get shouldBe 2
    awaitDirs(before)
  }

  // ---- Prometheus meters ------------------------------------------------------------------------

  private def meters() = new io.micrometer.core.instrument.simple.SimpleMeterRegistry

  private def count(reg: io.micrometer.core.instrument.simple.SimpleMeterRegistry, tags: String*) =
    Option(reg.find("qod_data_edge_requests_total").tags(tags*).counter()).fold(0.0)(_.count())

  private def aborts(
      reg: io.micrometer.core.instrument.simple.SimpleMeterRegistry,
      format: String
  ) =
    Option(
      reg
        .find("qod_data_edge_stream_aborts_total")
        .tags("route", "rows", "format", format)
        .counter()
    ).fold(0.0)(_.count())

  private def rejections(
      reg: io.micrometer.core.instrument.simple.SimpleMeterRegistry,
      reason: String
  ) =
    Option(reg.find("qod_data_edge_rejections_total").tags("reason", reason).counter())
      .fold(0.0)(_.count())

  "the meters" should "count answers by route template, format and status, never by path" in {
    val reg = meters()
    val fx  = fixture(metrics = new RestEdgeInstruments(reg))
    okOf(rows(fx, "customer"))
    okOf(rows(fx, "customer", "format=csv"))
    errOf(rows(fx, "ghost"))
    errOf(
      fx.handlers
        .rows("acme", "acme_lake", "main", "c1", req(auth = List("Bearer nope")))
        .unsafeRunSync()
    )
    okOf(fx.handlers.schemas("acme", "acme_lake", req()).unsafeRunSync())
    count(reg, "route", "rows", "format", "json", "status", "200") shouldBe 1.0
    count(reg, "route", "rows", "format", "csv", "status", "200") shouldBe 1.0
    count(reg, "route", "rows", "format", "none", "status", "404") shouldBe 1.0
    count(reg, "route", "rows", "format", "none", "status", "401") shouldBe 1.0
    count(reg, "route", "schemas", "format", "json", "status", "200") shouldBe 1.0
    reg.get("qod_data_edge_request_seconds").tags("route", "rows").timers().size should be > 0
    // Only template names and fixed vocabularies ever become label values.
    val tags = reg.getMeters.toArray.toList
      .map(_.asInstanceOf[io.micrometer.core.instrument.Meter].getId)
      .flatMap(_.getTags.toArray.toList.map(_.asInstanceOf[io.micrometer.core.instrument.Tag]))
    tags.filter(_.getKey == "route").map(_.getValue).toSet should contain only ("rows", "schemas")
    // `le` is the duration's fixed buckets, as a simple registry shows them.
    tags.map(_.getKey).toSet should contain only ("route", "format", "status", "le")
  }

  it should "count the page budget's 503 as an edge_busy rejection, metered once" in {
    val reg    = meters()
    val budget = RestPageBudget.forHeap(1024L * 1024, 10L * 1024 * 1024, 1.minute)
    budget.reserve("other", 1.second).unsafeRunSync() shouldBe true
    val fx = fixture(pageBudget = budget, metrics = new RestEdgeInstruments(reg))
    errOf(rows(fx, "customer"))._3.error shouldBe "edge_busy"
    rejections(reg, "edge_busy") shouldBe 1.0
    count(reg, "route", "rows", "format", "none", "status", "503") shouldBe 1.0
    budget.release("other").unsafeRunSync()
  }

  it should "time a streamed answer when its body ends, and count an aborted one" in {
    val reg = meters()
    val fx  = fixture(metrics = new RestEdgeInstruments(reg))
    val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow")))
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 0.0
    drain(s)
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 1.0
    aborts(reg, "arrow") shouldBe 0.0
    val broken = fixture(metrics = new RestEdgeInstruments(reg), respond = Some(failing(1)))
    val b      = streamedOf(okOf(rows(broken, "customer", "format=arrow&limit=2500")))
    b.bytes.compile.drain.attempt.unsafeRunSync().isLeft shouldBe true
    aborts(reg, "arrow") shouldBe 1.0
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 2.0
  }

  it should "count a body its client abandons mid-way as an abort, once" in {
    val reg = meters()
    val fx  = fixture(metrics = new RestEdgeInstruments(reg), dataRows = 3000)
    val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000")))
    // The client goes away mid-body: the server cancels the stream, which did not fail.
    val reading =
      s.bytes.chunks.evalMap(_ => IO.sleep(1.second)).compile.drain.start.unsafeRunSync()
    Thread.sleep(300)
    reading.cancel.unsafeRunSync()
    aborts(reg, "arrow") shouldBe 1.0
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 1.0
    awaitClosed(fx, 2)
  }

  it should "meter a body that is never started once it is released, and only then" in {
    val reg = meters()
    val fx  = fixture(cfg = baseCfg.copy(maxStreamSec = 1), metrics = new RestEdgeInstruments(reg))
    val s   = streamedOf(okOf(rows(fx, "customer", "format=arrow")))
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 0.0
    awaitClosed(fx, 2)
    val until = System.nanoTime() + 5.seconds.toNanos
    while aborts(reg, "arrow") == 0.0 && System.nanoTime() < until do Thread.sleep(5)
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 1.0
    aborts(reg, "arrow") shouldBe 1.0
    // Started after its release, the body fails at once; that is the same answer, not a second.
    s.bytes.compile.drain.attempt.unsafeRunSync().isLeft shouldBe true
    count(reg, "route", "rows", "format", "arrow", "status", "200") shouldBe 1.0
    aborts(reg, "arrow") shouldBe 1.0
  }

  it should "count a Parquet body over its cap as a parquet_cap rejection" in {
    assumeParquet()
    val reg = meters()
    val fx  = fixture(
      cfg = baseCfg.copy(maxConcurrentParquet = 1),
      metrics = new RestEdgeInstruments(reg)
    )
    val first = streamedOf(okOf(rows(fx, "customer", "format=parquet")))
    errOf(parquetAs(fx, CarolToken))._3.error shouldBe "too_many_requests"
    rejections(reg, "parquet_cap") shouldBe 1.0
    rejections(reg, "user_cap") shouldBe 0.0
    count(reg, "route", "rows", "format", "none", "status", "429") shouldBe 1.0
    drain(first)
    count(reg, "route", "rows", "format", "parquet", "status", "200") shouldBe 1.0
  }

  // ---- the failed-auth throttle -----------------------------------------------------------------

  private def rowsAs(fx: Fixture, token: String, client: String, table: String = "customer") =
    fx.handlers
      .rows("acme", "acme_lake", "main", table, req(auth = List(s"Bearer $token"), client = client))
      .unsafeRunSync()

  "the failed-auth throttle" should "never count a request that presented no credential to look up" in {
    // No header, Basic, a bearer that is neither a PAT nor a JWS: refused with no lookup, so not
    // the load the throttle sheds, and never a way to block everyone behind one address.
    val fx      = fixture()
    val without = List(Nil, List("Basic dXNlcjpwYXNz"), List("Bearer not-a-token"))
    (1 to 30).foreach { _ =>
      without.foreach { auth =>
        val refused = errOf(
          fx.handlers
            .rows(
              "acme",
              "acme_lake",
              "main",
              "customer",
              req(auth = auth, client = "198.51.100.7")
            )
            .unsafeRunSync()
        )
        refused._1 shouldBe StatusCode.Unauthorized
      }
    }
    fx.patLookups.get shouldBe 0
    okOf(rowsAs(fx, Token, "198.51.100.7"))
  }

  it should "answer 429 to a blocked client, valid token included, before any PAT lookup" in {
    val reg = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val fx  = fixture(metrics = new RestEdgeInstruments(reg))
    (1 to 20).foreach { i =>
      withClue(s"failure $i")(
        errOf(rowsAs(fx, "qod_pat_garbage", "198.51.100.9"))._1 shouldBe StatusCode.Unauthorized
      )
    }
    // The 21st failure is one too many: it is answered 429 and blocks the client.
    val blocked = errOf(rowsAs(fx, "qod_pat_garbage", "198.51.100.9"))
    (blocked._1, blocked._3.error) shouldBe (StatusCode.TooManyRequests, "too_many_auth_failures")
    header(blocked._2, "Retry-After") shouldBe Some("300")
    val lookupsBefore = fx.patLookups.get
    val valid         = errOf(rowsAs(fx, Token, "198.51.100.9"))
    (valid._1, valid._3.error) shouldBe (StatusCode.TooManyRequests, "too_many_auth_failures")
    header(valid._2, "Retry-After") shouldBe Some("300")
    fx.patLookups.get shouldBe lookupsBefore
    fx.calls shouldBe empty
    reg.counter("qod_data_edge_rejections_total", "reason", "auth_failures").count() shouldBe 2.0
    // Another client is untouched.
    okOf(rowsAs(fx, Token, "198.51.100.10"))
  }

  it should "count the tenant and tools 403s as authentication failures" in {
    val tools = fixture(TokenRestriction.Unrestricted.copy(tools = Some(Set("run_sql"))))
    (1 to 20).foreach(_ => errOf(rowsAs(tools, Token, "c1"))._3.error shouldBe "forbidden")
    errOf(rowsAs(tools, Token, "c1"))._3.error shouldBe "too_many_auth_failures"
    val tenant = fixture()
    (1 to 20).foreach(_ => errOf(rowsAs(tenant, OtherToken, "c1"))._3.error shouldBe "forbidden")
    errOf(rowsAs(tenant, OtherToken, "c1"))._3.error shouldBe "too_many_auth_failures"
  }

  it should "count a refused OIDC bearer like a refused PAT" in {
    val fx = fixture()
    (1 to 20).foreach(_ =>
      errOf(rowsAs(fx, "eyJhbGciOiJSUzI1NiJ9.e30.c2ln", "c1"))._1 shouldBe StatusCode.Unauthorized
    )
    errOf(rowsAs(fx, "eyJhbGciOiJSUzI1NiJ9.e30.c2ln", "c1"))._3.error shouldBe
      "too_many_auth_failures"
  }

  it should "never throttle an authenticated principal's acl_denied, 404 or 400 floods" in {
    val fx = fixture()
    (1 to 30).foreach { _ =>
      errOf(rowsAs(fx, Token, "c1", table = "ghost"))._3.error shouldBe "not_found"
      errOf(
        fx.handlers
          .rows("acme", "acme_lake", "main", "customer", req("c_id=bogus.1", client = "c1"))
          .unsafeRunSync()
      )._3.error shouldBe "invalid_filter"
      errOf(
        fx.handlers
          .rows("acme", "acme_lake", "main", "customer", req("pool=nope", client = "c1"))
          .unsafeRunSync()
      )._3.error shouldBe "not_found"
    }
    okOf(rowsAs(fx, Token, "c1"))
    val denying: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else IO.pure(Left(RouterFailure.AccessDenied("access denied: acme_lake.main.customer")))
    val acl = fixture(respond = Some(denying))
    (1 to 30).foreach(_ => errOf(rowsAs(acl, Token, "c1"))._3.error shouldBe "acl_denied")
    errOf(rowsAs(acl, Token, "c1"))._3.error shouldBe "acl_denied"
  }

  it should "not reset its count on a success" in {
    val fx = fixture()
    (1 to 20).foreach(_ => errOf(rowsAs(fx, "qod_pat_garbage", "c1")))
    okOf(rowsAs(fx, Token, "c1"))
    errOf(rowsAs(fx, "qod_pat_garbage", "c1"))._3.error shouldBe "too_many_auth_failures"
  }

  it should "answer every other client's failing credential 401, however many clients fail" in {
    val t  = new AuthThrottle(20, 60, 300, maxEntries = 100000, clock = () => 0L)
    val fx = fixture(throttle = Some(t))
    // A run spread over many keys blocks none of them, and never turns into 429 for the rest.
    val statuses =
      (1 to 200).map(i => errOf(rowsAs(fx, s"qod_pat_guess$i", s"10.0.${i / 250}.${i % 250}"))._1)
    statuses.distinct shouldBe Vector(StatusCode.Unauthorized)
    okOf(rowsAs(fx, Token, "c4"))
  }

  it should "answer 503 auth_unavailable to a JWT its provider could not judge, never counted" in {
    // One failure allowed per window: a single counted refusal would block the client.
    val t   = new AuthThrottle(1, 60, 300, maxEntries = 100, clock = () => 0L)
    val reg = meters()
    for e <- List(RestError.AuthUnavailable, RestError.AuthBusy) do
      val fx = fixture(
        throttle = Some(t),
        oidcResolver = Some((_, _) => Left(e)),
        metrics = new RestEdgeInstruments(reg)
      )
      (1 to 5).foreach { _ =>
        val (status, headers, body) = errOf(
          fx.handlers
            .rows(
              "acme",
              "acme_lake",
              "main",
              "customer",
              req(auth = List(s"Bearer $Jwt"), client = "c-idp")
            )
            .unsafeRunSync()
        )
        (status, body.error) shouldBe (StatusCode.ServiceUnavailable, "auth_unavailable")
        header(headers, "Retry-After") shouldBe Some(RestResponses.RetryAfterSec.toString)
      }
      fx.calls shouldBe empty
    t.blockedFor("c-idp") shouldBe None
    // Each has a reason of its own: a provider's outage is told from the edge's own gate.
    rejections(reg, "auth_unavailable") shouldBe 5.0
    rejections(reg, "oidc_busy") shouldBe 5.0
  }

  it should "use the throttle it is given, the one the routes check" in {
    val t = new AuthThrottle(1, 60, 300, maxEntries = 100)
    (1 to 2).foreach(_ => t.recordFailure("c9"))
    val fx = fixture(throttle = Some(t))
    errOf(rowsAs(fx, Token, "c9"))._3.error shouldBe "too_many_auth_failures"
    fx.patLookups.get shouldBe 0
    // Each route checks it.
    errOf(
      fx.handlers.schemas("acme", "acme_lake", req(client = "c9")).unsafeRunSync()
    )._3.error shouldBe "too_many_auth_failures"
  }

  // ---- the per-user in-flight cap ---------------------------------------------------------------

  /** A responder whose every call waits on `gate`; `arrived` counts the calls that reached it. */
  private def gated(gate: CountDownLatch, arrived: AtomicInteger): AtomicInteger => Responder =
    closes =>
      sql =>
        IO(arrived.incrementAndGet()) *> IO.blocking(gate.await(10, TimeUnit.SECONDS)) *>
          defaultResponder(closes, 1)(sql)

  private def awaitCount(n: AtomicInteger, target: Int): Unit =
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while n.get < target && System.nanoTime() < deadline do Thread.sleep(5)
    n.get shouldBe target

  private def awaitDrained(lim: UserLimiter): Unit =
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while lim.inFlightTotal > 0 && System.nanoTime() < deadline do Thread.sleep(5)
    Thread.sleep(100)
    lim.inFlightTotal shouldBe 0

  /** Freed exactly once: the owner's cap of one slot is still exactly one slot. */
  private def assertOneSlotLeft(lim: UserLimiter): Unit =
    lim.tryAcquire(("acme", "u-pat-1")) should not be empty
    lim.tryAcquire(("acme", "u-pat-1")) shouldBe None

  "the per-user cap" should "admit maxConcurrentPerUser parallel requests and answer the next 429" in {
    val reg     = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val fx      =
      fixture(respond = Some(gated(gate, arrived)), metrics = new RestEdgeInstruments(reg))
    fx.limiter.perUser shouldBe 4
    val fibers = (1 to 4).map(_ => IO(rows(fx, "customer")).start.unsafeRunSync())
    awaitCount(arrived, 4)
    val fifth = errOf(rows(fx, "customer"))
    (fifth._1, fifth._3.error) shouldBe (StatusCode.TooManyRequests, "too_many_requests")
    header(fifth._2, "Retry-After") shouldBe Some("1")
    arrived.get shouldBe 4 // the refused request never reached the executor
    reg.counter("qod_data_edge_rejections_total", "reason", "user_cap").count() shouldBe 1.0
    gate.countDown()
    fibers.map(_.joinWithNever.unsafeRunSync()).foreach(okOf)
    awaitDrained(fx.limiter)
  }

  it should "share one budget across every PAT of the same owner, not across owners" in {
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val fx      = fixture(
      respond = Some(gated(gate, arrived)),
      limiter = Some(new UserLimiter(perUser = 1, total = 64))
    )
    val first = IO(rowsAs(fx, Token, "c1")).start.unsafeRunSync()
    awaitCount(arrived, 1)
    errOf(rowsAs(fx, Token2, "c1"))._3.error shouldBe "too_many_requests"
    val carol = IO(rowsAs(fx, CarolToken, "c1")).start.unsafeRunSync()
    awaitCount(arrived, 2)
    gate.countDown()
    okOf(first.joinWithNever.unsafeRunSync())
    carol.joinWithNever.unsafeRunSync()
    awaitDrained(fx.limiter)
  }

  it should "answer 503 edge_busy when the edge's slots are all held, whoever asks" in {
    val reg     = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val fx      = fixture(
      respond = Some(gated(gate, arrived)),
      limiter = Some(new UserLimiter(perUser = 4, total = 1)),
      metrics = new RestEdgeInstruments(reg)
    )
    val first = IO(rowsAs(fx, Token, "c1")).start.unsafeRunSync()
    awaitCount(arrived, 1)
    val full = errOf(rowsAs(fx, CarolToken, "c2"))
    (full._1, full._3.error) shouldBe (StatusCode.ServiceUnavailable, "edge_busy")
    header(full._2, "Retry-After") shouldBe Some(RestResponses.RetryAfterSec.toString)
    reg.counter("qod_data_edge_rejections_total", "reason", "edge_busy").count() shouldBe 1.0
    reg.find("qod_data_edge_rejections_total").tags("reason", "user_cap").counter() shouldBe null
    gate.countDown()
    okOf(first.joinWithNever.unsafeRunSync())
  }

  it should "refuse a request over the cap before any catalog lookup or target resolution" in {
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val fx      = fixture(
      respond = Some(gated(gate, arrived)),
      limiter = Some(new UserLimiter(perUser = 1, total = 64))
    )
    val first = IO(rows(fx, "customer")).start.unsafeRunSync()
    awaitCount(arrived, 1)
    val (catalogs, calls) = (fx.catalogs.get, fx.calls.size)
    errOf(rows(fx, "customer"))._3.error shouldBe "too_many_requests"
    val detail = fx.handlers.table("acme", "acme_lake", "main", "customer", req()).unsafeRunSync()
    errOf(detail)._3.error shouldBe "too_many_requests"
    // Even a database that does not exist: the slot comes before the target.
    errOf(rows(fx, "customer", db = "acme_nope"))._3.error shouldBe "too_many_requests"
    errOf(fx.handlers.schemas("acme", "acme_lake", req()).unsafeRunSync())._3.error shouldBe
      "too_many_requests"
    fx.catalogs.get shouldBe catalogs
    fx.calls.size shouldBe calls
    gate.countDown()
    okOf(first.joinWithNever.unsafeRunSync())
  }

  it should "hold the slot past a 504 until the node call completes, then free it exactly once" in {
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val lim     = new UserLimiter(perUser = 1, total = 64)
    val fx      = fixture(
      respond = Some(gated(gate, arrived)),
      stmtTimeout = Some(200.millis),
      limiter = Some(lim)
    )
    errOf(rows(fx, "customer"))._1 shouldBe StatusCode.GatewayTimeout
    lim.inFlight(("acme", "u-pat-1")) shouldBe 1
    errOf(rows(fx, "customer"))._3.error shouldBe "too_many_requests"
    gate.countDown()
    awaitDrained(lim)
    fx.closes.get shouldBe 1 // the late probe result was closed, and only once
    assertOneSlotLeft(lim)
  }

  it should "free the slot exactly once when the client disconnects while the node call runs" in {
    val gate    = new CountDownLatch(1)
    val arrived = new AtomicInteger()
    val lim     = new UserLimiter(perUser = 1, total = 64)
    val fx      = fixture(respond = Some(gated(gate, arrived)), limiter = Some(lim))
    val fiber   =
      fx.handlers.rows("acme", "acme_lake", "main", "customer", req()).start.unsafeRunSync()
    awaitCount(arrived, 1)
    fiber.cancel.unsafeRunSync()
    lim.inFlightTotal shouldBe 1 // the node is still working
    gate.countDown()
    awaitDrained(lim)
    fx.closes.get shouldBe 1
    assertOneSlotLeft(lim)
  }

  it should "free the slot exactly once when the client disconnects mid-read" in {
    val reading                            = new CountDownLatch(1)
    val gate                               = new CountDownLatch(1)
    val lim                                = new UserLimiter(perUser = 1, total = 64)
    val stream: AtomicInteger => Responder = closes =>
      sql =>
        if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
        else
          IO {
            val inner  = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3)")
            val reader = new GatedReader(inner, reading, gate)
            Right(
              QueryResult(
                reader,
                () => { closes.incrementAndGet(); reader.close() },
                "n-data",
                1L
              )
            )
          }
    val fx    = fixture(respond = Some(stream), limiter = Some(lim))
    val fiber =
      fx.handlers.rows("acme", "acme_lake", "main", "customer", req()).start.unsafeRunSync()
    reading.await(5, TimeUnit.SECONDS) shouldBe true
    // The disconnect: cancelling waits for the blocking read, then the finalizer runs.
    val cancel = fiber.cancel.start.unsafeRunSync()
    Thread.sleep(50)
    lim.inFlightTotal shouldBe 1
    gate.countDown()
    cancel.joinWithNever.unsafeRunSync()
    awaitDrained(lim)
    fx.closes.get shouldBe 2 // probe and data, each exactly once
    assertOneSlotLeft(lim)
  }

  it should "be held by a streamed body until the body ends" in {
    val lim = new UserLimiter(perUser = 1, total = 64)
    val fx  = fixture(limiter = Some(lim))
    val ok  = okOf(rows(fx, "customer", "format=arrow"))
    // The handler answered; the body, which owns the data result, still holds the slot.
    lim.inFlight(("acme", "u-pat-1")) shouldBe 1
    errOf(rows(fx, "customer"))._3.error shouldBe "too_many_requests"
    arrowIds(drain(streamedOf(ok))) shouldBe Vector(0, 1, 2)
    awaitDrained(lim)
    assertOneSlotLeft(lim)
  }

  it should "be freed once when the client abandons a streamed body mid-way" in {
    val lim = new UserLimiter(perUser = 1, total = 64)
    val fx  = fixture(limiter = Some(lim), dataRows = 3000)
    val ok  = okOf(rows(fx, "customer", "format=arrow"))
    lim.inFlightTotal shouldBe 1
    // The server stops pulling after the first chunk (the client went away).
    streamedOf(ok).bytes.take(1).compile.drain.unsafeRunSync()
    awaitDrained(lim)
    fx.closes.get shouldBe 2
    assertOneSlotLeft(lim)
  }

  /** A node result over `inner` whose second read blocks: on `gate`, deaf to the interrupt and to
    * the close (a read inside a native library), unless `interruptible`. Its first close blocks on
    * `hang` (a DISCONNECT the node never answers); a later close returns at once.
    */
  private final class HangingCloseReader(
      inner: ArrowReader,
      gate: CountDownLatch,
      hang: CountDownLatch,
      interruptible: Boolean
  ) extends ArrowReader(TestArrow.sharedAllocator):
    private var reads                     = 0
    private val closing                   = new AtomicBoolean(false)
    val readReturned                      = new AtomicBoolean(false)
    override def loadNextBatch(): Boolean =
      reads += 1
      if reads == 2 then
        if interruptible then Thread.sleep(10000)
        else
          var done = false
          while !done do
            try done = gate.await(10, TimeUnit.SECONDS)
            catch case _: InterruptedException => ()
        readReturned.set(true)
      val more = inner.loadNextBatch()
      if more then
        val batch = new VectorUnloader(inner.getVectorSchemaRoot).getRecordBatch
        try loadRecordBatch(batch)
        finally batch.close()
      more
    override def close(closeReadSource: Boolean): Unit =
      if closing.compareAndSet(false, true) then
        hang.await(10, TimeUnit.SECONDS): Unit
        super.close(closeReadSource)
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit = inner.close()
    override protected def readSchema(): Schema    = inner.getVectorSchemaRoot.getSchema

  private def blockingClose(reader: => HangingCloseReader): AtomicInteger => Responder = closes =>
    sql =>
      if sql.endsWith("LIMIT 0") then defaultResponder(closes, 1)(sql)
      else
        IO {
          val r = reader
          Right(QueryResult(r, () => { closes.incrementAndGet(); r.close() }, "n-data", 1L))
        }

  it should "stay held by a stream aborted at maxStreamSec until its node read has returned" in {
    val gate  = new CountDownLatch(1)
    val hang  = new CountDownLatch(0)
    val lim   = new UserLimiter(perUser = 1, total = 64)
    val inner = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3000)")
    val fx    = fixture(
      cfg = baseCfg.copy(maxStreamSec = 1),
      respond =
        Some(blockingClose(new HangingCloseReader(inner, gate, hang, interruptible = false))),
      limiter = Some(lim)
    )
    val s       = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000")))
    val drained = s.bytes.compile.drain.attempt.unsafeToFuture()
    try
      // Past the deadline the stream is aborted, but the node read it forced is still running:
      // the node call's share of the slot is not given back under it.
      Thread.sleep(1600)
      lim.inFlight(("acme", "u-pat-1")) shouldBe 1
    finally gate.countDown()
    scala.concurrent.Await.result(drained, 5.seconds).left.toOption.get shouldBe
      a[java.util.concurrent.TimeoutException]
    awaitDrained(lim)
    fx.closes.get shouldBe 2
    assertOneSlotLeft(lim)
  }

  it should "abort a stream at maxStreamSec even when closing the node result blocks" in {
    // A node that accepts TCP and never answers the DISCONNECT the close sends.
    val hang  = new CountDownLatch(1)
    val lim   = new UserLimiter(perUser = 1, total = 64)
    val inner = TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3000)")
    val fx    = fixture(
      cfg = baseCfg.copy(maxStreamSec = 1),
      respond = Some(
        blockingClose(
          new HangingCloseReader(inner, new CountDownLatch(0), hang, interruptible = true)
        )
      ),
      limiter = Some(lim)
    )
    try
      val s       = streamedOf(okOf(rows(fx, "customer", "format=arrow&limit=3000")))
      val t0      = System.nanoTime()
      val drained = s.bytes.compile.drain.attempt.unsafeToFuture()
      // The interrupt is not held back by the close: the read returns, the stream ends.
      scala.concurrent.Await.result(drained, 5.seconds).left.toOption.get shouldBe
        a[java.util.concurrent.TimeoutException]
      millisSince(t0) should be < 3000L
      awaitDrained(lim)
    finally hang.countDown()
  }

  "the executor" should "get the token's restriction without its stmtTimeoutMs, the edge's own wait applying it" in {
    val r  = TokenRestriction.Unrestricted.copy(maxRows = Some(500), stmtTimeoutMs = Some(5000))
    val fx = fixture(restriction = r)
    okOf(rows(fx, "customer"))
    fx.calls should not be empty
    fx.calls.foreach(_.caller.restriction shouldBe r.copy(stmtTimeoutMs = None))
  }
