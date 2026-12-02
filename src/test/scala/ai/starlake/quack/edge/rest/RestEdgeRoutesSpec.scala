package ai.starlake.quack.edge.rest

import ai.starlake.quack.RestEdgeConfig
import ai.starlake.quack.ondemand.api.ErrorResponse
import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import io.circe.{ACursor, Json}
import org.http4s.{Header as H4sHeader, Headers, Method, Request, Response, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString
import sttp.model.{Header, StatusCode}
import sttp.tapir.server.ServerEndpoint

import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/** The REST data edge's routes on the manager's listener, driven as an `HttpRoutes` (no socket):
  * which requests the edge claims, the gates, the in-flight cap, the headers every response
  * carries, and how a page body leaves. The transport (Ember limits, TLS) is the manager's and is
  * covered by its own specs. The handlers are canned server logic over the real
  * [[RestEdgeEndpoints]].
  */
class RestEdgeRoutesSpec extends AnyFlatSpec with Matchers:

  private def cfg(maxConcurrentRequests: Int = 8) = RestEdgeConfig(
    enabled = true,
    defaultLimit = 10,
    maxRows = 100,
    maxResponseBytes = 1L << 20,
    stmtTimeoutSec = 5,
    maxConcurrentRequests = maxConcurrentRequests
  )

  /** What a handler received, as JSON. */
  private def echo(tenant: String, req: RestRequest): Json = Json.obj(
    "tenant"        -> Json.fromString(tenant),
    "rawQuery"      -> Json.fromString(req.rawQuery),
    "requestId"     -> Json.fromString(req.requestId),
    "authorization" -> Json.fromValues(req.authorization.map(Json.fromString)),
    "accept"        -> req.accept.fold(Json.Null)(Json.fromString),
    "client"        -> Json.fromString(req.client),
    "note"          -> Json.fromString("é漢😀")
  )

  private def ok(body: String) =
    RestEdgeRoutes.toTapir(RestRequest(Nil, None, "", ""))(
      Right(RestOk(List(Header("Content-Type", "application/json")), BodyBytes.of(body)))
    )

  /** A streamed answer of `pieces`, its trailers left in the request's slot. */
  private def streamedOk(req: RestRequest, pieces: List[String], trailer: (String, String)) =
    RestEdgeRoutes.toTapir(req)(
      Right(
        RestOk(
          List(Header("Content-Type", "application/vnd.apache.arrow.stream")),
          RestBody.Streamed(
            fs2.Stream.emits(pieces).covary[IO].through(fs2.text.utf8.encode),
            IO.pure(List(Header(trailer._1, trailer._2)))
          )
        )
      )
    )

  /** `/rows` echoes what the handler received; `/schemas` answers a handler-made 404. */
  private val canned: List[ServerEndpoint[RestEdgeEndpoints.Caps, IO]] = List(
    RestEdgeEndpoints.readRows.serverLogic { case (tenant, _, _, _, req) =>
      IO.pure(ok(echo(tenant, req).noSpaces))
    },
    RestEdgeEndpoints.listSchemas.serverLogic { _ =>
      IO.pure(
        Left(
          (StatusCode.NotFound, List(Header("Retry-After", "5")), ErrorResponse("not_found", "x"))
        )
      )
    },
    RestEdgeEndpoints.listTables.serverLogic { _ =>
      IO.raiseError(new IllegalStateException("secret-detail"))
    }
  )

  private val edge = new RestEdgeRoutes(cfg(), canned)

  private val RowsPath = "/data/v1/tenant/acme/database/acme_lake/schemas/main/tables/t/rows"

  private def request(
      path: String,
      method: Method = Method.GET,
      headers: Seq[(String, String)] = Nil
  ): Request[IO] =
    // A target starting with `//` would parse as an authority; the server sees a path whose
    // first segments are empty (what Ember makes of `////data/...` on the wire), so build that.
    val uri =
      if path.startsWith("//") then Uri(path = Uri.Path.unsafeFromString(path))
      else Uri.unsafeFromString(path)
    Request[IO](
      method,
      uri,
      headers = Headers(headers.map((k, v) => H4sHeader.Raw(CIString(k), v)).toList)
    )

  /** The edge's answer to a request it claims. */
  private def run(
      req: Request[IO],
      routes: RestEdgeRoutes = edge
  ): (Response[IO], String) =
    val resp = routes.routes.orNotFound.run(req).unsafeRunSync()
    (resp, new String(resp.body.compile.to(Array).unsafeRunSync(), UTF_8))

  private def get(path: String, headers: (String, String)*): (Response[IO], String) =
    run(request(path, headers = headers))

  private def header(resp: Response[IO], name: String): Option[String] =
    resp.headers.get(CIString(name)).map(_.head.value)

  private def json(body: String): ACursor =
    io.circe.parser.parse(body).fold(e => fail(s"not JSON: $body ($e)"), _.hcursor)

  private val SecurityHeaders = List(
    "X-Content-Type-Options"  -> "nosniff",
    "Content-Security-Policy" -> "default-src 'none'; frame-ancestors 'none'",
    "Referrer-Policy"         -> "no-referrer"
  )

  private def assertEdgeHeaders(resp: Response[IO]): Unit =
    SecurityHeaders.foreach((k, v) => header(resp, k) shouldBe Some(v))
    header(resp, "X-Request-Id").getOrElse("") should fullyMatch regex "[0-9a-f-]{36}"
    header(resp, "Server") shouldBe None
    header(resp, "Strict-Transport-Security") shouldBe None

  // ---- what the edge claims ---------------------------------------------------------------------

  "a request outside /data/" should "not be claimed, whatever its method" in {
    for
      path   <- List("/api/tenant/list", "/mcp", "/ui/", "/", "/datax/v1", "/api/data/v1/x", "/d")
      method <- List(Method.GET, Method.POST)
    do
      withClue(s"$method $path") {
        edge.routes.run(request(path, method)).value.unsafeRunSync() shouldBe None
      }
  }

  "a spelling of a manager path under /data/" should "be answered by the edge, never fall through" in {
    for path <- List(
        "/data/../api/auth/whoami",
        "/data/%2e%2e/api/auth/whoami",
        "/data/%2E%2E/api/tenant/list",
        "//data/v1/x",
        "/%64ata/v1/x",
        "/data",
        "/data/"
      )
    do
      withClue(path) {
        RestEdgeRoutes.claims(request(path)) shouldBe true
        val resp = edge.routes.run(request(path)).value.unsafeRunSync()
        resp.map(_.status.code) shouldBe Some(404)
        val r    = resp.get
        val body = new String(r.body.compile.to(Array).unsafeRunSync(), UTF_8)
        json(body).get[String]("error") shouldBe Right("not_found")
        assertEdgeHeaders(r)
      }
  }

  it should "reach a data route when it decodes to one" in {
    for path <- List(s"/$RowsPath", RowsPath.replaceFirst("^/data", "/%64ata")) do
      withClue(path) {
        val (resp, body) = get(path)
        resp.status.code shouldBe 200
        json(body).get[String]("tenant") shouldBe Right("acme")
      }
  }

  // ---- routing and the raw request --------------------------------------------------------------

  "a GET on a route" should "reach the handler with the raw query, every Authorization and a fresh id" in {
    val (resp, body) = get(
      s"$RowsPath?c=eq.1+2&d=%2B&e=a%20b",
      "Authorization" -> "Bearer qod_pat_x",
      "Authorization" -> "Bearer qod_pat_y",
      "X-Request-Id"  -> "client-chosen-id",
      "Accept"        -> "text/csv"
    )
    resp.status.code shouldBe 200
    header(resp, "Content-Type") shouldBe Some("application/json")
    val c = json(body)
    c.get[String]("rawQuery") shouldBe Right("c=eq.1+2&d=%2B&e=a%20b")
    c.get[List[String]]("authorization") shouldBe Right(
      List("Bearer qod_pat_x", "Bearer qod_pat_y")
    )
    c.get[String]("accept") shouldBe Right("text/csv")
    val rid = header(resp, "X-Request-Id").getOrElse("")
    c.get[String]("requestId") shouldBe Right(rid)
    rid should not be "client-chosen-id"
    resp.headers.get(CIString("X-Request-Id")).map(_.size) shouldBe Some(1)
    assertEdgeHeaders(resp)
    header(resp, "Vary") shouldBe Some("Authorization")
    header(resp, "Cache-Control") shouldBe Some("private, no-cache")
    // A buffered body goes out whole, with its length in bytes, not characters.
    header(resp, "Content-Length") shouldBe Some(body.getBytes(UTF_8).length.toString)
    c.get[String]("note") shouldBe Right("é漢😀")
  }

  it should "give every request its own id" in {
    val ids = List.fill(3)(header(get(RowsPath)._1, "X-Request-Id").getOrElse(""))
    ids.distinct.size shouldBe 3
  }

  "a session cookie" should "never reach the handler as a credential" in {
    val (alone, aloneBody) = get(RowsPath, "Cookie" -> "qod_session=s3cr3t")
    alone.status.code shouldBe 200
    json(aloneBody).get[List[String]]("authorization") shouldBe Right(Nil)
    aloneBody should not include "s3cr3t"
    val (both, bothBody) =
      get(RowsPath, "Cookie" -> "qod_session=s3cr3t", "Authorization" -> "Bearer qod_pat_x")
    both.status.code shouldBe 200
    json(bothBody).get[List[String]]("authorization") shouldBe Right(List("Bearer qod_pat_x"))
  }

  it should "keep the handler's own error headers and body" in {
    val (resp, body) = get("/data/v1/tenant/acme/database/acme_lake/schemas")
    resp.status.code shouldBe 404
    header(resp, "Retry-After") shouldBe Some("5")
    json(body).get[String]("error") shouldBe Right("not_found")
    assertEdgeHeaders(resp)
  }

  "an unknown path under /data/" should "get the JSON 404 with every edge header" in {
    for path <- List("/data/v1/nope", "/data/v2/tenant/acme/database/acme_lake/schemas") do
      withClue(path) {
        val (resp, body) = get(path)
        resp.status.code shouldBe 404
        header(resp, "Content-Type") shouldBe Some("application/json")
        json(body).get[String]("error") shouldBe Right("not_found")
        assertEdgeHeaders(resp)
        header(resp, "Cache-Control") shouldBe Some("private, no-cache")
      }
  }

  "a handler that fails" should "get a 500 with every edge header and no detail" in {
    val (resp, body) = get("/data/v1/tenant/acme/database/acme_lake/schemas/main/tables")
    resp.status.code shouldBe 500
    body should not include "secret-detail"
    assertEdgeHeaders(resp)
  }

  // ---- gates ------------------------------------------------------------------------------------

  "a method other than GET" should "get 405 with Allow: GET" in {
    for
      m <- List(Method.POST, Method.HEAD, Method.PUT, Method.DELETE, Method.OPTIONS, Method.PATCH)
      path <- List(RowsPath, "/data/v1/nope")
    do
      withClue(s"$m $path") {
        val (resp, _) = run(request(path, m))
        resp.status.code shouldBe 405
        header(resp, "Allow") shouldBe Some("GET")
        assertEdgeHeaders(resp)
      }
  }

  "a GET that carries a body" should "get 400 with Connection: close, the body unread" in {
    val reached = new java.util.concurrent.atomic.AtomicInteger()
    val counted = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        IO(reached.incrementAndGet()) *> IO.pure(ok(echo(t, req).noSpaces))
      })
    )
    for framing <- List("Content-Length" -> "1000000000", "Transfer-Encoding" -> "chunked") do
      withClue(framing) {
        val (resp, body) = run(request(RowsPath, headers = List(framing)), counted)
        resp.status.code shouldBe 400
        header(resp, "Connection").map(_.toLowerCase) shouldBe Some("close")
        json(body).get[String]("error") shouldBe Right("invalid_request")
        assertEdgeHeaders(resp)
      }
    reached.get() shouldBe 0
    // An empty body announced as such is no body.
    run(request(RowsPath, headers = List("Content-Length" -> "0")), counted)._1.status.code shouldBe
      200
  }

  // ---- in-flight cap ----------------------------------------------------------------------------

  "the in-flight cap" should "answer 503 edge_busy past it, and free its permit once a response is made" in {
    val (entered, gate) =
      (Deferred.unsafe[IO, Unit], Deferred.unsafe[IO, Unit])
    val blocking = new RestEdgeRoutes(
      cfg(maxConcurrentRequests = 1),
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        entered.complete(()).attempt *> gate.get *> IO.pure(ok(echo(t, req).noSpaces))
      })
    )
    val app     = blocking.routes.orNotFound
    val program =
      for
        first <- app.run(request(RowsPath)).start
        _     <- entered.get.timeout(5.seconds)
        busy  <- app.run(request(RowsPath))
        busyB <- busy.body.compile.to(Array)
        _     <- gate.complete(())
        // The first response is produced; its body is never pulled.
        firstResp <- first.joinWithNever.timeout(5.seconds)
        third     <- app.run(request(RowsPath)).timeout(5.seconds)
      yield (busy, new String(busyB, UTF_8), firstResp, third)
    val (busy, busyBody, firstResp, third) = program.unsafeRunSync()
    busy.status.code shouldBe 503
    json(busyBody).get[String]("error") shouldBe Right("edge_busy")
    header(busy, "Retry-After") shouldBe Some(RestResponses.RetryAfterSec.toString)
    assertEdgeHeaders(busy)
    firstResp.status.code shouldBe 200
    third.status.code shouldBe 200
  }

  it should "not count a refused request against the cap" in {
    val one = new RestEdgeRoutes(cfg(maxConcurrentRequests = 1), canned)
    (1 to 3).foreach(_ => run(request(RowsPath, Method.POST), one)._1.status.code shouldBe 405)
    run(request(RowsPath), one)._1.status.code shouldBe 200
  }

  // ---- the page body ----------------------------------------------------------------------------

  "a page body" should "reach the stream in chunks no bigger than WriteChunkBytes, whole" in {
    // fs2's TLS write buffer grows to the largest chunk written and never shrinks: one chunk per
    // page would leave every keep-alive connection holding a page's worth of heap after the page
    // budget had given it back.
    val page = "x" * (3 * RestEdgeRoutes.WriteChunkBytes + 17)
    val big  = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic(_ => IO.pure(ok(page))))
    )
    val chunks = big.routes.orNotFound
      .run(request(RowsPath))
      .flatMap(_.body.chunks.map(_.toArray).compile.toList)
      .unsafeRunSync()
    chunks.map(_.length).sum shouldBe page.length
    chunks.map(_.length).max should be <= RestEdgeRoutes.WriteChunkBytes
    new String(chunks.flatten.toArray, UTF_8) shouldBe page
  }

  it should "give its page budget back once the body has been written, not before" in {
    val budget = RestPageBudget.forHeap(1024L, 64L * 1024 * 1024, 1.hour)
    val held   = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        budget.reserve(req.requestId, 1.second).as(ok(echo(t, req).noSpaces))
      }),
      pageBudget = budget
    )
    val resp = held.routes.orNotFound.run(request(RowsPath)).unsafeRunSync()
    val rid  = header(resp, "X-Request-Id").getOrElse("")
    budget.holds(rid) shouldBe true
    resp.body.compile.drain.unsafeRunSync()
    budget.holds(rid) shouldBe false
  }

  it should "keep its page budget while a slow client reads it, past the unpulled backstop" in {
    val page   = "x" * (3 * RestEdgeRoutes.WriteChunkBytes + 17)
    val budget = RestPageBudget.forHeap(1024L, 64L * 1024 * 1024, 100.millis)
    val held   = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic { case (_, _, _, _, req) =>
        budget.reserve(req.requestId, 1.second) *>
          budget.settle(req.requestId, page.length.toLong).as(ok(page))
      }),
      pageBudget = budget
    )
    val resp = held.routes.orNotFound.run(request(RowsPath)).unsafeRunSync()
    val rid  = header(resp, "X-Request-Id").getOrElse("")
    // The client stalls after the first chunk for longer than the backstop's hold.
    val stalled = resp.body.chunks.zipWithIndex
      .evalMap { (_, i) =>
        if i == 0 then IO.sleep(400.millis) *> IO(budget.holds(rid)) else IO.pure(true)
      }
      .compile
      .toList
      .unsafeRunSync()
    stalled.forall(identity) shouldBe true
    budget.holds(rid) shouldBe false
  }

  // ---- a streamed body --------------------------------------------------------------------------

  "a streamed body" should "go out with no Content-Length, its trailers attached to the response" in {
    val streaming = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic { case (_, _, _, _, req) =>
        IO.pure(streamedOk(req, List("piece-1;", "piece-2;"), "X-QoD-Truncated" -> "true"))
      })
    )
    val (resp, body) = run(request(RowsPath), streaming)
    resp.status.code shouldBe 200
    body shouldBe "piece-1;piece-2;"
    header(resp, "Content-Length") shouldBe None
    header(resp, "Content-Type") shouldBe Some("application/vnd.apache.arrow.stream")
    assertEdgeHeaders(resp)
    val trailers = resp.trailerHeaders.unsafeRunSync()
    trailers.get(CIString("X-QoD-Truncated")).map(_.head.value) shouldBe Some("true")
  }

  "a buffered body" should "keep its Content-Length and carry no trailers" in {
    val (resp, body) = get(RowsPath)
    header(resp, "Content-Length") shouldBe Some(body.getBytes(UTF_8).length.toString)
    resp.trailerHeaders.unsafeRunSync().headers shouldBe empty
  }

  "a streamed body's page budget" should "be given back when the stream fails after its first byte" in {
    val budget    = RestPageBudget.forHeap(1024L, 64L * 1024 * 1024, 1.hour)
    val streaming = new RestEdgeRoutes(
      cfg(),
      List(RestEdgeEndpoints.readRows.serverLogic { case (_, _, _, _, req) =>
        budget.reserve(req.requestId, 1.second) *>
          budget.settle(req.requestId, 2048L) *>
          IO.pure(
            RestEdgeRoutes.toTapir(req)(
              Right(
                RestOk(
                  List(Header("Content-Type", "application/vnd.apache.arrow.stream")),
                  RestBody.Streamed(
                    fs2.Stream.emit[IO, Byte](1) ++
                      fs2.Stream.raiseError[IO](new RuntimeException("node went away")),
                    IO.pure(Nil)
                  )
                )
              )
            )
          )
      }),
      pageBudget = budget
    )
    val resp = streaming.routes.orNotFound.run(request(RowsPath)).unsafeRunSync()
    val rid  = header(resp, "X-Request-Id").getOrElse("")
    budget.holds(rid) shouldBe true
    resp.body.compile.drain.attempt.unsafeRunSync().isLeft shouldBe true
    budget.holds(rid) shouldBe false
  }

  // ---- CORS -------------------------------------------------------------------------------------

  private val App = "https://app.example.com"

  private def withOrigins(
      origins: String,
      endpoints: List[ServerEndpoint[RestEdgeEndpoints.Caps, IO]] = canned,
      max: Int = 8
  ) =
    new RestEdgeRoutes(cfg(max).copy(corsAllowedOrigins = origins), endpoints)

  private def preflight(
      routes: RestEdgeRoutes,
      origin: String,
      method: String = "GET",
      path: String = RowsPath
  ): Response[IO] =
    run(
      request(
        path,
        Method.OPTIONS,
        List(
          "Origin"                         -> origin,
          "Access-Control-Request-Method"  -> method,
          "Access-Control-Request-Headers" -> "authorization"
        )
      ),
      routes
    )._1

  "CORS" should "be off by default: no CORS header, and a preflight stays a 405" in {
    val (resp, _) = get(RowsPath, "Origin" -> App)
    resp.status.code shouldBe 200
    header(resp, "Access-Control-Allow-Origin") shouldBe None
    header(resp, "Vary") shouldBe Some("Authorization")
    preflight(edge, App).status.code shouldBe 405
  }

  it should "answer an allowed origin's preflight for GET with Authorization and Accept" in {
    val resp = preflight(withOrigins(App), App)
    resp.status.code shouldBe 204
    header(resp, "Access-Control-Allow-Origin") shouldBe Some(App)
    header(resp, "Access-Control-Allow-Methods") shouldBe Some("GET")
    header(resp, "Access-Control-Allow-Headers") shouldBe Some("Authorization, Accept")
    header(resp, "Access-Control-Max-Age") shouldBe Some(RestCors.MaxAgeSec.toString)
    header(resp, "Access-Control-Allow-Credentials") shouldBe None
    header(resp, "Vary").getOrElse("") should include("Origin")
    assertEdgeHeaders(resp)
  }

  it should "answer a preflight ahead of the in-flight cap and without reaching a route" in {
    val (entered, gate) = (Deferred.unsafe[IO, Unit], Deferred.unsafe[IO, Unit])
    val reached         = new java.util.concurrent.atomic.AtomicInteger()
    val one             = withOrigins(
      App,
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        IO(reached.incrementAndGet()) *> entered.complete(()).attempt *> gate.get *>
          IO.pure(ok(echo(t, req).noSpaces))
      }),
      max = 1
    )
    val app     = one.routes.orNotFound
    val program =
      for
        first <- app.run(request(RowsPath)).start
        _     <- entered.get.timeout(5.seconds)
        pre   <- IO(preflight(one, App))
        // Even under a path no route serves.
        other <- IO(preflight(one, App, path = "/data/v1/nope"))
        _     <- gate.complete(())
        _     <- first.joinWithNever.timeout(5.seconds)
      yield (pre, other)
    val (pre, other) = program.unsafeRunSync()
    pre.status.code shouldBe 204
    other.status.code shouldBe 204
    reached.get() shouldBe 1
  }

  it should "grant nothing to another origin, or to another method" in {
    val routes = withOrigins(App)
    val other  = preflight(routes, "https://evil.example")
    other.status.code shouldBe 204
    header(other, "Access-Control-Allow-Origin") shouldBe None
    header(other, "Access-Control-Allow-Methods") shouldBe None
    val post = preflight(routes, App, method = "POST")
    post.status.code shouldBe 204
    header(post, "Access-Control-Allow-Origin") shouldBe None
    header(post, "Access-Control-Expose-Headers") shouldBe None
  }

  it should "vary a preflight's answer on what it asked, granted or not" in {
    val routes = withOrigins(App)
    for resp <- List(
        preflight(routes, App),
        preflight(routes, "https://evil.example"),
        preflight(routes, App, method = "POST")
      )
    do
      val vary = header(resp, "Vary").getOrElse("").split(",").map(_.trim).toList
      vary should contain allOf (
        "Origin",
        "Access-Control-Request-Method",
        "Access-Control-Request-Headers"
      )
      vary.count(_ == "Origin") shouldBe 1
    // An ordinary answer does not vary on them.
    val (resp, _) = run(request(RowsPath, headers = List("Origin" -> App)), routes)
    header(resp, "Vary").getOrElse("") should not include "Access-Control-Request"
  }

  it should "keep an OPTIONS that is not a preflight a 405" in {
    val routes = withOrigins(App)
    run(request(RowsPath, Method.OPTIONS), routes)._1.status.code shouldBe 405
    run(request(RowsPath, Method.OPTIONS, List("Origin" -> App)), routes)._1.status.code shouldBe
      405
  }

  it should "mark every response, errors included, and expose the edge's headers to the origin" in {
    val routes  = withOrigins(App)
    val (ok, _) = run(request(RowsPath, headers = List("Origin" -> App)), routes)
    ok.status.code shouldBe 200
    header(ok, "Access-Control-Allow-Origin") shouldBe Some(App)
    header(ok, "Access-Control-Expose-Headers") shouldBe Some(RestCors.ExposeHeaders)
    header(ok, "Access-Control-Expose-Headers").getOrElse("") should include("X-QoD-Limit")
    header(ok, "Access-Control-Allow-Credentials") shouldBe None
    header(ok, "Vary") shouldBe Some("Authorization, Origin")
    for (path, code) <- List(
        "/data/v1/nope"                                               -> 404,
        "/data/v1/tenant/acme/database/acme_lake/schemas"             -> 404,
        "/data/v1/tenant/acme/database/acme_lake/schemas/main/tables" -> 500
      )
    do
      withClue(path) {
        val (err, _) = run(request(path, headers = List("Origin" -> App)), routes)
        err.status.code shouldBe code
        header(err, "Access-Control-Allow-Origin") shouldBe Some(App)
        header(err, "Vary").getOrElse("") should include("Origin")
      }
    val (refused, _) = run(request(RowsPath, Method.POST, List("Origin" -> App)), routes)
    refused.status.code shouldBe 405
    header(refused, "Access-Control-Allow-Origin") shouldBe Some(App)
    val (other, _) =
      run(request(RowsPath, headers = List("Origin" -> "https://evil.example")), routes)
    header(other, "Access-Control-Allow-Origin") shouldBe None
    header(other, "Vary") shouldBe Some("Authorization, Origin")
  }

  it should "merge Origin into the Vary a handler set, once" in {
    def varying(v: String) = withOrigins(
      App,
      List(RestEdgeEndpoints.readRows.serverLogic { _ =>
        IO.pure(
          RestEdgeRoutes.toTapir(RestRequest(Nil, None, "", ""))(
            Right(
              RestOk(
                List(Header("Content-Type", "application/json"), Header("Vary", v)),
                BodyBytes.of("[]")
              )
            )
          )
        )
      })
    )
    header(get(RowsPath, "Origin" -> App)._1, "Vary") shouldBe Some("Authorization")
    header(
      run(request(RowsPath, headers = List("Origin" -> App)), varying("Authorization, Accept"))._1,
      "Vary"
    ) shouldBe
      Some("Authorization, Accept, Origin")
    header(
      run(request(RowsPath, headers = List("Origin" -> App)), varying("Authorization, origin"))._1,
      "Vary"
    ) shouldBe
      Some("Authorization, origin")
  }

  it should "answer * to any origin when configured with a star, never with credentials" in {
    val (resp, _) =
      run(
        request(RowsPath, headers = List("Origin" -> "https://anywhere.example")),
        withOrigins("*")
      )
    header(resp, "Access-Control-Allow-Origin") shouldBe Some("*")
    header(resp, "Access-Control-Allow-Credentials") shouldBe None
    header(
      preflight(withOrigins("*"), "https://anywhere.example"),
      "Access-Control-Allow-Origin"
    ) shouldBe
      Some("*")
  }

  it should "leave every request outside /data/ unclaimed, a preflight included" in {
    val routes = withOrigins("*")
    for path <- List("/api/tenant/list", "/mcp", "/ui/") do
      withClue(path) {
        routes.routes
          .run(
            request(
              path,
              Method.OPTIONS,
              List("Origin" -> App, "Access-Control-Request-Method" -> "GET")
            )
          )
          .value
          .unsafeRunSync() shouldBe None
      }
  }

  // ---- meters of the answers the routes give themselves -----------------------------------------

  private def meter(
      reg: io.micrometer.core.instrument.simple.SimpleMeterRegistry,
      route: String,
      status: String
  ): Double =
    Option(
      reg
        .find("qod_data_edge_requests_total")
        .tags("route", route, "format", "none", "status", status)
        .counter()
    ).fold(0.0)(_.count())

  "the routes' own answers" should "be metered without a route, and a route's answer not at all" in {
    val reg    = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val routes = new RestEdgeRoutes(
      cfg().copy(corsAllowedOrigins = App),
      canned,
      metrics = new ai.starlake.quack.observability.metrics.RestEdgeInstruments(reg)
    )
    run(request("/data/v1/nope"), routes)._1.status.code shouldBe 404
    run(request(RowsPath, Method.POST), routes)._1.status.code shouldBe 405
    run(request(RowsPath, headers = List("Content-Length" -> "5")), routes)._1.status.code shouldBe
      400
    preflight(routes, App).status.code shouldBe 204
    // A route's answers are the handlers' to meter (canned logic here meters nothing).
    run(request(RowsPath), routes)._1.status.code shouldBe 200
    run(request("/data/v1/tenant/acme/database/acme_lake/schemas"), routes)._1.status.code shouldBe
      404
    meter(reg, "none", "404") shouldBe 1.0
    meter(reg, "none", "405") shouldBe 1.0
    meter(reg, "none", "400") shouldBe 1.0
    meter(reg, "preflight", "204") shouldBe 1.0
    reg.find("qod_data_edge_requests_total").counters().size shouldBe 4
    reg
      .find("qod_data_edge_request_seconds")
      .tags("route", "none")
      .timer()
      .count() shouldBe 3L
    reg.find("qod_data_edge_rejections_total").counters().size shouldBe 0
  }

  it should "count the in-flight cap's 503 as an edge_busy rejection" in {
    val reg             = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val (entered, gate) = (Deferred.unsafe[IO, Unit], Deferred.unsafe[IO, Unit])
    val one             = new RestEdgeRoutes(
      cfg(maxConcurrentRequests = 1),
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        entered.complete(()).attempt *> gate.get *> IO.pure(ok(echo(t, req).noSpaces))
      }),
      metrics = new ai.starlake.quack.observability.metrics.RestEdgeInstruments(reg)
    )
    val app  = one.routes.orNotFound
    val busy =
      (for
        first <- app.run(request(RowsPath)).start
        _     <- entered.get.timeout(5.seconds)
        busy  <- app.run(request(RowsPath))
        _     <- gate.complete(())
        _     <- first.joinWithNever.timeout(5.seconds)
      yield busy).unsafeRunSync()
    busy.status.code shouldBe 503
    meter(reg, "none", "503") shouldBe 1.0
    reg.counter("qod_data_edge_rejections_total", "reason", "edge_busy").count() shouldBe 1.0
  }

  // ---- the failed-auth throttle -----------------------------------------------------------------

  /** `req` as Ember hands it over from the TCP peer `peer`. */
  private def from(req: Request[IO], peer: String): Request[IO] =
    val addr = com.comcast.ip4s.SocketAddress(
      com.comcast.ip4s.IpAddress.fromString(peer).get,
      com.comcast.ip4s.Port.fromInt(40000).get
    )
    req.withAttribute(Request.Keys.ConnectionInfo, Request.Connection(addr, addr, false))

  /** A throttle that blocks a key at its second failure, for 300 s. */
  private def strictThrottle = new AuthThrottle(1, 60, 300, maxEntries = 100)

  "the client key" should "be the TCP peer, and X-Forwarded-For only behind a trusted proxy" in {
    val trusting = new RestEdgeRoutes(cfg().copy(trustedProxies = "10.0.0.0/8"), canned)
    def clientOf(routes: RestEdgeRoutes, peer: String, xff: Option[String]) =
      val req = request(RowsPath, headers = xff.toList.map("X-Forwarded-For" -> _))
      json(run(from(req, peer), routes)._2).get[String]("client")
    // No trusted proxy: the header is ignored, whoever sent it.
    clientOf(edge, "203.0.113.9", Some("198.51.100.7")) shouldBe Right("203.0.113.9")
    // Behind a trusted proxy: the right-most untrusted hop.
    clientOf(trusting, "10.0.0.1", Some("192.0.2.1, 198.51.100.7, 10.0.0.2")) shouldBe
      Right("198.51.100.7")
    // A peer outside the list cannot choose its key.
    clientOf(trusting, "203.0.113.9", Some("198.51.100.7")) shouldBe Right("203.0.113.9")
    // IPv6 is keyed per /64.
    clientOf(edge, "2001:db8:1:2::99", None) shouldBe Right("2001:db8:1:2::/64")
  }

  it should "warn once per process when X-Forwarded-For arrives from an untrusted peer" in {
    val warned                  = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    def routes(trusted: String) =
      new RestEdgeRoutes(cfg().copy(trustedProxies = trusted), canned, warn = warned.add(_): Unit)
    val untrusted = routes("")
    (1 to 3).foreach(_ =>
      run(
        from(request(RowsPath, headers = List("X-Forwarded-For" -> "198.51.100.7")), "10.0.0.1"),
        untrusted
      )
    )
    warned.size shouldBe 1
    warned.peek() shouldBe RestEdgeRoutes.UntrustedForwardWarning
    warned.peek() should include("QOD_DATA_EDGE_TRUSTED_PROXIES")
    // Neither the client's nor the peer's address is printed.
    warned.peek() should not include "198.51.100.7"
    warned.peek() should not include "10.0.0.1"
    warned.clear()
    // A trusted peer's header, or a request with none, says nothing.
    val trusting = routes("10.0.0.0/8")
    run(
      from(request(RowsPath, headers = List("X-Forwarded-For" -> "198.51.100.7")), "10.0.0.1"),
      trusting
    )
    run(from(request(RowsPath), "203.0.113.9"), trusting)
    warned shouldBe empty
    // A peer outside a non-empty list is warned about too: a list that misses the proxy.
    run(
      from(request(RowsPath, headers = List("X-Forwarded-For" -> "198.51.100.7")), "192.0.2.1"),
      trusting
    )
    warned.size shouldBe 1
  }

  it should "never be read from a header the client sets on its own" in {
    val (_, body) = get(RowsPath, "X-Forwarded-For" -> "198.51.100.7")
    json(body).get[String]("client") shouldBe Right(RestClientKey.Unknown)
  }

  "a client blocked for failed authentication" should "get 429 on every request, before the preflight, the gates and the in-flight cap" in {
    val throttle        = strictThrottle
    val reg             = new io.micrometer.core.instrument.simple.SimpleMeterRegistry
    val (entered, gate) = (Deferred.unsafe[IO, Unit], Deferred.unsafe[IO, Unit])
    val reached         = new java.util.concurrent.atomic.AtomicInteger()
    val routes          = new RestEdgeRoutes(
      cfg(maxConcurrentRequests = 1).copy(corsAllowedOrigins = App),
      List(RestEdgeEndpoints.readRows.serverLogic { case (t, _, _, _, req) =>
        IO(reached.incrementAndGet()) *> entered.complete(()).attempt *> gate.get *>
          IO.pure(ok(echo(t, req).noSpaces))
      }),
      metrics = new ai.starlake.quack.observability.metrics.RestEdgeInstruments(reg),
      throttle = Some(throttle)
    )
    val Blocked = "203.0.113.9"
    throttle.recordFailure(Blocked) shouldBe false
    throttle.recordFailure(Blocked) shouldBe true
    val app          = routes.routes.orNotFound
    val preflightReq = request(
      RowsPath,
      Method.OPTIONS,
      List("Origin" -> App, "Access-Control-Request-Method" -> "GET")
    )
    val program =
      for
        // Another client takes the only in-flight permit and holds it.
        first <- app.run(from(request(RowsPath), "198.51.100.1")).start
        _     <- entered.get.timeout(5.seconds)
        get   <- app.run(from(request(RowsPath), Blocked))
        getB  <- get.body.compile.to(Array)
        post  <- app.run(from(request(RowsPath, Method.POST), Blocked))
        pre   <- app.run(from(preflightReq, Blocked))
        miss  <- app.run(from(request("/data/v1/nope"), Blocked))
        other <- app.run(from(request(RowsPath), "198.51.100.2"))
        _     <- gate.complete(())
        _     <- first.joinWithNever.timeout(5.seconds)
      yield (get, new String(getB, UTF_8), post, pre, miss, other)
    val (blocked, body, post, pre, miss, other) = program.unsafeRunSync()
    blocked.status.code shouldBe 429
    json(body).get[String]("error") shouldBe Right("too_many_auth_failures")
    header(blocked, "Retry-After") shouldBe Some("300")
    assertEdgeHeaders(blocked)
    List(post, pre, miss).foreach(_.status.code shouldBe 429)
    // Another client is untouched: here the in-flight cap's 503, as before.
    other.status.code shouldBe 503
    reached.get shouldBe 1
    reg.counter("qod_data_edge_rejections_total", "reason", "auth_failures").count() shouldBe 4.0
    meter(reg, "none", "429") shouldBe 4.0
  }

  it should "carry CORS headers for an allowed origin, and be let through once the block ends" in {
    val now      = new java.util.concurrent.atomic.AtomicLong(0L)
    val throttle = new AuthThrottle(1, 60, 300, maxEntries = 100, clock = () => now.get)
    val routes   = new RestEdgeRoutes(
      cfg().copy(corsAllowedOrigins = App),
      canned,
      throttle = Some(throttle)
    )
    (1 to 2).foreach(_ => throttle.recordFailure("203.0.113.9"))
    val (blocked, _) =
      run(from(request(RowsPath, headers = List("Origin" -> App)), "203.0.113.9"), routes)
    blocked.status.code shouldBe 429
    header(blocked, "Access-Control-Allow-Origin") shouldBe Some(App)
    now.set(300_000L)
    run(from(request(RowsPath), "203.0.113.9"), routes)._1.status.code shouldBe 200
  }

  "RestUnstarted" should "run every registered action, in order, at most once" in {
    val ran = scala.collection.mutable.ListBuffer.empty[String]
    val u   = new RestUnstarted
    u.onRelease(IO(ran += "metering").void).unsafeRunSync()
    u.onRelease(IO.raiseError(new IllegalStateException("boom"))).unsafeRunSync()
    u.onRelease(IO(ran += "slot").void).unsafeRunSync()
    u.fire.attempt.unsafeRunSync().isLeft shouldBe true
    u.fire.unsafeRunSync()
    ran.toList shouldBe List("metering", "slot")
  }

  it should "run an action registered after it fired at once, so a late registration is not lost" in {
    // The watchdog can release a body before the metering registers (a first batch that took
    // nearly maxStreamSec leaves the watchdog no time): the request must still be counted.
    val ran = scala.collection.mutable.ListBuffer.empty[String]
    val u   = new RestUnstarted
    u.fire.unsafeRunSync()
    u.onRelease(IO(ran += "metering").void).unsafeRunSync()
    ran.toList shouldBe List("metering")
    u.fire.unsafeRunSync()
    ran.toList shouldBe List("metering")
  }
