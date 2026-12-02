package ai.starlake.quack.edge.rest

import ai.starlake.quack.RestEdgeConfig
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.comcast.ip4s.{Host, Port}
import org.http4s.ember.server.EmberServerBuilder
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.model.Header
import sttp.tapir.server.ServerEndpoint

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*

/** The REST data edge's bodies on the wire: [[RestEdgeRoutes]] served by Ember on a free port, the
  * way `ManagerServer` mounts it, driven by a raw socket so the framing itself is visible.
  *
  * A buffered page goes out with its `Content-Length`; a streamed one goes out chunked, its trailer
  * fields after the last chunk; a stream that fails after its first byte ends with the connection
  * dropped and NO terminating chunk, so a client never reads a cut stream as a whole page; and the
  * page budget is given back once the body has ended, cleanly or not.
  */
class RestEdgeRoutesWireSpec extends AnyFlatSpec with Matchers:

  private val cfg = RestEdgeConfig(
    enabled = true,
    defaultLimit = 10,
    maxRows = 100,
    maxResponseBytes = 1024L,
    stmtTimeoutSec = 5,
    maxConcurrentRequests = 8
  )

  private val RowsPath = "/data/v1/tenant/acme/database/acme_lake/schemas/main/tables/t/rows"

  /** One page budget for the whole spec: each request reserves and settles its own share. */
  private val budget = RestPageBudget.forHeap(1024L, 64L * 1024 * 1024, 1.hour)

  /** Request ids the routes minted, in order. */
  private val minted = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  /** `?mode=buffered|ok|fail`: a buffered page, a whole stream with a trailer, or a stream that
    * fails after its first piece. Every answer holds a page of the budget.
    */
  private val canned: List[ServerEndpoint[RestEdgeEndpoints.Caps, IO]] = List(
    RestEdgeEndpoints.readRows.serverLogic { case (_, _, _, _, req) =>
      val pieces = fs2.Stream.emits((1 to 3).map(i => s"piece-$i;")).covary[IO]
      val body   =
        if req.rawQuery == "mode=fail" then
          pieces.take(1).through(fs2.text.utf8.encode) ++
            fs2.Stream.raiseError[IO](new RuntimeException("node went away"))
        else pieces.through(fs2.text.utf8.encode)
      val ok =
        if req.rawQuery == "mode=buffered" then
          RestOk(List(Header("Content-Type", "application/json")), BodyBytes.of("""{"a":1}"""))
        else
          RestOk(
            List(
              Header("Content-Type", "application/vnd.apache.arrow.stream"),
              Header("Trailer", RestEdgeHandlers.StreamedTrailers)
            ),
            RestBody.Streamed(
              body,
              IO.pure(
                List(Header("X-QoD-Content-Range", "0-2/*"), Header("X-QoD-Truncated", "true"))
              )
            )
          )
      budget.reserve(req.requestId, 1.second) *>
        budget.settle(req.requestId, 2048L) *>
        IO.pure(RestEdgeRoutes.toTapir(req)(Right(ok)))
    }
  )

  private def withEdge[A](f: Int => A): A = withEdgeOf(cfg)(f)

  private def withEdgeOf[A](c: RestEdgeConfig)(f: Int => A): A =
    val edge = new RestEdgeRoutes(
      c,
      canned,
      newRequestId = () => {
        val id = java.util.UUID.randomUUID().toString
        minted.add(id)
        id
      },
      pageBudget = budget
    )
    EmberServerBuilder
      .default[IO]
      .withHost(Host.fromString("127.0.0.1").get)
      .withPort(Port.fromInt(0).get)
      .withHttpApp(edge.routes.orNotFound)
      .build
      .use(server => IO.blocking(f(server.addressIp4s.port.value)))
      .unsafeRunSync()

  /** Everything the server sends for `request` until it closes the connection (or goes silent). */
  private def raw(port: Int, request: String): String =
    val socket = new Socket()
    try
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(5000)
      socket.getOutputStream.write(request.getBytes(UTF_8))
      socket.getOutputStream.flush()
      val out = new ByteArrayOutputStream()
      val buf = new Array[Byte](8192)
      var n   = 0
      try while { n = socket.getInputStream.read(buf); n >= 0 } do out.write(buf, 0, n)
      catch
        case _: SocketTimeoutException => ()
        case _: java.io.IOException    => () // a reset: the abort
      new String(out.toByteArray, UTF_8)
    finally socket.close()

  private def get(port: Int, query: String, extra: String = ""): String =
    raw(
      port,
      s"GET $RowsPath?$query HTTP/1.1\r\nHost: x\r\n${extra}Connection: close\r\n\r\n"
    )

  private def statusOf(resp: String): Int = resp.split(" ", 3)(1).toInt

  private def headerOf(resp: String, name: String): Option[String] =
    resp
      .split("\r\n\r\n", 2)(0)
      .split("\r\n")
      .drop(1)
      .collectFirst {
        case line if line.toLowerCase.startsWith(name.toLowerCase + ":") =>
          line.drop(name.length + 1).trim
      }

  private def bodyOf(resp: String): String = resp.split("\r\n\r\n", 2)(1)

  private def lastRid: String = minted.toArray(new Array[String](0)).last

  private def awaitReleased(rid: String): Unit =
    val until = System.nanoTime() + 5.seconds.toNanos
    while budget.holds(rid) && System.nanoTime() < until do Thread.sleep(5)
    budget.holds(rid) shouldBe false

  "a buffered body" should "go out with its Content-Length, not chunked" in
    withEdge { port =>
      val resp = get(port, "mode=buffered")
      statusOf(resp) shouldBe 200
      headerOf(resp, "Content-Length") shouldBe Some("7")
      headerOf(resp, "Transfer-Encoding") shouldBe None
      bodyOf(resp) shouldBe """{"a":1}"""
      awaitReleased(lastRid)
    }

  "a streamed body" should "go out chunked, with its trailers after the last chunk" in
    withEdge { port =>
      val resp = get(port, "mode=ok", "TE: trailers\r\n")
      statusOf(resp) shouldBe 200
      headerOf(resp, "Transfer-Encoding").map(_.toLowerCase) shouldBe Some("chunked")
      headerOf(resp, "Content-Length") shouldBe None
      headerOf(resp, "Trailer") shouldBe Some("X-QoD-Content-Range, X-QoD-Truncated")
      val body = bodyOf(resp)
      body should include("piece-1;")
      body should include("piece-3;")
      // The last chunk, then the trailer field, then the end of the message.
      body should endWith("0\r\nX-QoD-Content-Range: 0-2/*\r\nX-QoD-Truncated: true\r\n\r\n")
      // Never `Content-Range`, which RFC 9110 forbids in a trailer section.
      body should not include "\r\nContent-Range:"
      awaitReleased(lastRid)
    }

  it should "abort the connection on an error after the first byte, never end it cleanly" in
    withEdge { port =>
      val resp = get(port, "mode=fail")
      statusOf(resp) shouldBe 200
      val body = bodyOf(resp)
      body should include("piece-1;")
      body should not include "piece-2;"
      // No terminating zero-length chunk: a client sees a broken transfer, not a short page.
      body should not include "0\r\n\r\n"
      body should not include "X-QoD-Truncated"
      // The aborted body gives its page back all the same.
      awaitReleased(lastRid)
    }

  "a CORS preflight" should "be answered 204 on the wire, with the grant and no credentials" in
    withEdgeOf(cfg.copy(corsAllowedOrigins = "https://app.example.com")) { port =>
      val resp = raw(
        port,
        s"OPTIONS $RowsPath HTTP/1.1\r\nHost: x\r\nOrigin: https://app.example.com\r\n" +
          "Access-Control-Request-Method: GET\r\n" +
          "Access-Control-Request-Headers: authorization\r\nConnection: close\r\n\r\n"
      )
      statusOf(resp) shouldBe 204
      headerOf(resp, "Access-Control-Allow-Origin") shouldBe Some("https://app.example.com")
      headerOf(resp, "Access-Control-Allow-Methods") shouldBe Some("GET")
      headerOf(resp, "Access-Control-Allow-Credentials") shouldBe None
      // The streamed answer exposes its paging header to the origin's scripts.
      val got = get(port, "mode=ok", "Origin: https://app.example.com\r\n")
      statusOf(got) shouldBe 200
      headerOf(got, "Access-Control-Allow-Origin") shouldBe Some("https://app.example.com")
      headerOf(got, "Access-Control-Expose-Headers").getOrElse("") should include("X-QoD-Limit")
      headerOf(got, "Vary").getOrElse("") should include("Origin")
    }
