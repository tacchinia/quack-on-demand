package ai.starlake.quack.edge.rest

import ai.starlake.quack.RestEdgeConfig
import ai.starlake.quack.observability.metrics.RestEdgeInstruments
import ai.starlake.quack.ondemand.api.ErrorResponse
import ai.starlake.quack.ondemand.api.Dtos.given
import cats.data.{Kleisli, OptionT}
import cats.effect.IO
import cats.effect.std.Semaphore
import cats.effect.unsafe.implicits.global
import cats.syntax.semigroupk.*
import com.typesafe.scalalogging.LazyLogging
import io.circe.syntax.*
import org.http4s.{Header, HttpRoutes, MediaType, Method, Request, Response, Status}
import org.http4s.headers.{`Content-Type`, Connection}
import org.typelevel.ci.{CIString, CIStringSyntax}
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.http4s.Http4sServerInterpreter

import java.util.UUID

/** The REST data edge's routes on the manager's listener: every request under `/data/` and nothing
  * else, served through Tapir from [[RestEdgeEndpoints]]. `ManagerServer` mounts them before its
  * own routes; a request whose first path segment is not `data` falls through to them untouched,
  * and every request whose first segment is `data` is answered here, a 404 included, so no spelling
  * under `/data/` (`/data/../api/...`, an encoded `..`) ever reaches a manager route. The segment
  * is read as the manager's API guard and Tapir read it: leading empty segments dropped, each
  * percent-decoded.
  *
  * Exposure is the reverse proxy's: one prefix rule (`/data/`) puts this edge, and only this edge,
  * on the public side; the admin API, the console and `/mcp` stay behind it.
  *
  * What lives here, because it applies to the edge's requests and not to the manager's:
  *   - the client key of the failed-auth throttle ([[AuthThrottle]]), resolved from the TCP peer
  *     and, only behind `trustedProxies`, `X-Forwarded-For` ([[RestClientKey]]), handed to the
  *     handlers as a request attribute; and the `429 too_many_auth_failures` (with `Retry-After`) a
  *     blocked client gets on EVERY request under `/data/`, ahead of everything below, the CORS
  *     preflight and the in-flight cap included: a blocked client costs no permit and no lookup;
  *   - the gates: `GET` only (405 otherwise), and a `GET` carrying `Content-Length > 0` or
  *     `Transfer-Encoding` is a 400 with `Connection: close`, its body never read (request desync);
  *   - at most `maxConcurrentRequests` requests being answered at once (from the gates to the
  *     response, its body's writing excluded), past which a request is answered `503 edge_busy` at
  *     once: the edge shares the manager's listener and must not take all its work;
  *   - a fresh `X-Request-Id` per request, set on the request the handlers read (a client's own is
  *     replaced, never echoed) and on every response;
  *   - the security headers and the caching defaults (`Cache-Control: private, no-cache` and `Vary:
  *     Authorization` unless the handler set its own);
  *   - a page's share of [[RestPageBudget]], given back once its body has been written (a streamed
  *     body's, once it has ended or been aborted);
  *   - the body written in slices of at most [[RestEdgeRoutes.WriteChunkBytes]]: a buffered page
  *     with its `Content-Length`, a streamed one (Arrow IPC, Parquet) chunked, with no
  *     `Content-Length`;
  *   - the trailer fields of a streamed answer, which Tapir cannot express: the route leaves them
  *     in the request's [[RestTrailers]] slot and they are attached here, written by Ember after
  *     the last chunk. A streamed body that fails after its first byte makes Ember drop the
  *     connection without the terminating chunk, so a client never reads a cut stream as whole;
  *   - CORS ([[RestCors]]), when origins are configured: the `OPTIONS` preflight, answered here
  *     ahead of the gates and the in-flight cap, and the CORS headers on every response the edge
  *     gives, errors included. Nothing outside `/data/` ever carries them;
  *   - the metering ([[RestEdgeInstruments]]) of what is answered here without a route: a
  *     preflight, a gate's refusal, the in-flight cap's 503 (also a rejection, `edge_busy`), a
  *     blocked client's 429 (also a rejection, `auth_failures`), an unknown path's 404 and an
  *     escaped error's 500. A route's answer is the handlers' to meter.
  *
  * Credentials are the handlers' ([[RestAuth]]): a PAT, or a JWT of the path tenant's own OIDC
  * provider, in `Authorization` only. The manager's session cookie, static API key and Basic auth
  * are never read here.
  */
final class RestEdgeRoutes(
    cfg: RestEdgeConfig,
    endpoints: List[ServerEndpoint[RestEdgeEndpoints.Caps, IO]],
    newRequestId: () => String = () => UUID.randomUUID().toString,
    /** The handlers' page budget: a request's share is given back once its response is written. */
    pageBudget: RestPageBudget = RestPageBudget.Unbounded,
    /** The edge's Prometheus meters, shared with the handlers: the routes meter their own answers,
      * and this class only what it answers without a route, so no answer is counted twice.
      */
    metrics: RestEdgeInstruments = RestEdgeInstruments.noop,
    /** The failed-auth throttle, the SAME instance the handlers record failures in; one of its own
      * (that nothing records in, so it never blocks) when left out.
      */
    throttle: Option[AuthThrottle] = None,
    /** Where the once-per-process warning about an untrusted `X-Forwarded-For` goes: stderr, as the
      * logger's default level (ERROR) would swallow it.
      */
    warn: String => Unit = msg => System.err.println(msg)
) extends LazyLogging:

  import RestEdgeRoutes.*
  import RestEdgeInstruments.{NoFormat, NoRoute, Preflight}

  private val tapirRoutes: HttpRoutes[IO] = Http4sServerInterpreter[IO]().toRoutes(endpoints)

  private val cors: RestCors = cfg.cors

  // Built from `cfg` when not given: a default parameter cannot refer to another one here.
  private val authThrottle: AuthThrottle = throttle.getOrElse(AuthThrottle(cfg, _ => ()))
  private val trustedProxies             = cfg.trustedProxyCidrs

  private val inFlight: Semaphore[IO] =
    Semaphore[IO](cfg.maxConcurrentRequests.toLong).unsafeRunSync()

  private val securityHeaders: List[Header.Raw] =
    List(
      Header.Raw(ci"X-Content-Type-Options", "nosniff"),
      Header.Raw(ci"Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"),
      Header.Raw(ci"Referrer-Policy", "no-referrer")
    )

  /** The edge headers every response carries: the request id, the security headers, and the caching
    * defaults unless the handler set its own (private, per `Authorization`).
    */
  private def decorate(resp: Response[IO], rid: String): Response[IO] =
    val withDefaults =
      List(
        Option.unless(resp.headers.get(ci"Cache-Control").isDefined)(
          Header.Raw(ci"Cache-Control", RestResponses.NoCache)
        ),
        Option.unless(resp.headers.get(ci"Vary").isDefined)(
          Header.Raw(ci"Vary", "Authorization")
        )
      ).flatten
    (Header.Raw(ci"X-Request-Id", rid) :: securityHeaders ++ withDefaults)
      .foldLeft(resp.removeHeader(ci"Server"))((r, h) => r.putHeaders(h))

  private def error(status: Status, code: String, message: String): Response[IO] =
    Response[IO](status)
      .withEntity(ErrorResponse(code, message).asJson.noSpaces)
      .withContentType(`Content-Type`(MediaType.application.json))

  /** The 404 of a path no route serves, metered as an answer without a route. */
  private def notFound(started: Long): HttpRoutes[IO] =
    Kleisli(_ =>
      OptionT.liftF(
        answeredHere(error(Status.NotFound, "not_found", "not found"), started, NoRoute)
      )
    )

  /** Meters an answer the edge gave without reaching a route (a route meters its own): `route` is
    * `preflight` for a CORS preflight, else `none`; a refusal of the in-flight cap or the throttle
    * also as its `rejection`.
    */
  private def answeredHere(
      resp: Response[IO],
      started: Long,
      route: String,
      rejection: Option[RestEdgeInstruments.Rejection] = None
  ): IO[Response[IO]] =
    IO.monotonic.map { now =>
      rejection.foreach(metrics.rejection)
      metrics.request(route, NoFormat, resp.status.code, now.toNanos - started)
      resp
    }

  /** Before any route: a response when the request is refused, else None. */
  private def gate(req: Request[IO]): Option[Response[IO]] =
    if req.method != Method.GET then
      Some(
        error(Status.MethodNotAllowed, "method_not_allowed", "only GET is supported")
          .putHeaders(Header.Raw(ci"Allow", "GET"))
      )
    else
      val framed = req.headers.get(ci"Transfer-Encoding").isDefined ||
        req.headers
          .get(ci"Content-Length")
          .exists(_.head.value.trim.toLongOption.forall(_ > 0))
      Option.when(framed)(
        error(Status.BadRequest, "invalid_request", "a GET request must not carry a body")
          .putHeaders(Connection.close)
      )

  /** The throttle key of a request: the TCP peer, or behind a trusted proxy the right-most
    * untrusted `X-Forwarded-For` hop ([[RestClientKey]]).
    */
  private def clientOf(req: Request[IO]): String =
    val peer         = req.remote.map(_.host.toInetAddress)
    val forwardedFor = req.headers.get(ci"X-Forwarded-For").fold(Nil)(_.toList.map(_.value))
    if forwardedFor.nonEmpty && peer.exists(p => !RestClientKey.trusts(trustedProxies, p)) then
      warnUntrustedForward()
    RestClientKey.keyOf(peer, forwardedFor, trustedProxies)

  private val untrustedForwardWarned = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Once per process: a request carried `X-Forwarded-For` from a peer outside `trustedProxies`.
    * The header was ignored (rightly, if that peer is a client); if the peer is the edge's own
    * proxy, every client behind it shares its throttle key. The peer's address is not printed: it
    * may be a client's, and the throttle's own logs name client keys at DEBUG only.
    */
  private def warnUntrustedForward(): Unit =
    if untrustedForwardWarned.compareAndSet(false, true) then warn(UntrustedForwardWarning)

  /** The 429 of a client blocked for failed authentication, with the seconds left on its block;
    * None when it is not blocked.
    */
  private def blocked(client: String): Option[Response[IO]] =
    authThrottle.blockedFor(client).map { left =>
      val e = RestError.TooManyAuthFailures(left)
      error(Status.TooManyRequests, e.code, e.message)
        .putHeaders(Header.Raw(ci"Retry-After", left.toString))
    }

  private def busy: Response[IO] =
    error(Status.ServiceUnavailable, RestError.Busy.code, RestError.Busy.message)
      .putHeaders(Header.Raw(ci"Retry-After", RestResponses.RetryAfterSec.toString))

  /** One request the edge claims: request id, throttle, preflight, gates, in-flight cap, routes,
    * headers; an escaped error is a decorated 500.
    */
  private def serve(req0: Request[IO]): IO[Response[IO]] =
    IO.monotonic.flatMap(started => serve(req0, started.toNanos))

  private def serve(req0: Request[IO], started: Long): IO[Response[IO]] =
    val rid      = newRequestId()
    val client   = clientOf(req0)
    val trailers = new RestTrailers
    val accept   = req0.headers.get(ci"Accept").map(_.toList.map(_.value).mkString(","))
    // `putHeaders` replaces: a client's own X-Request-Id never reaches the handlers.
    val base = req0
      .removeHeader(ci"Accept")
      .putHeaders(Header.Raw(ci"X-Request-Id", rid))
      .withAttribute(RestEdgeEndpoints.TrailersAttribute, trailers)
      .withAttribute(RestEdgeEndpoints.ClientAttribute, client)
    val req    = accept.fold(base)(a => base.withAttribute(RestEdgeEndpoints.AcceptAttribute, a))
    val origin = req0.headers.get(ci"Origin").map(_.head.value)
    // A blocked client is refused first, whatever it asks: before the preflight, the gates and the
    // in-flight cap, so it costs nothing at all. The handlers check again (a block may land while
    // a request is on its way to them).
    val refused = blocked(client)
    // A preflight is answered before the gates (it is an OPTIONS) and the in-flight cap: it costs
    // nothing and carries no credential.
    val pre      = if refused.isDefined then None else preflight(req, origin)
    val answered = (refused, pre) match
      case (Some(r), _) =>
        answeredHere(
          decorate(r, rid),
          started,
          NoRoute,
          Some(RestEdgeInstruments.Rejection.AuthFailures)
        )
      case (None, Some(p)) => answeredHere(decorate(p, rid), started, Preflight)
      case (None, None)    =>
        gate(req) match
          case Some(gated) => answeredHere(decorate(gated, rid), started, NoRoute)
          case None        =>
            // The permit covers computing the response, never writing it: a body a broken
            // connection never pulls would otherwise hold its permit for good. A streamed body's
            // first bytes are pulled by the handler, so they are inside it.
            IO.uncancelable { poll =>
              inFlight.tryAcquire.flatMap {
                case false =>
                  answeredHere(
                    decorate(busy, rid),
                    started,
                    NoRoute,
                    Some(RestEdgeInstruments.Rejection.EdgeBusy)
                  )
                case true =>
                  poll(respond(req, rid, trailers, started)).guarantee(inFlight.release)
              }
            }
    answered.map(withCors(_, origin, isPreflight = pre.isDefined))

  /** The answer to a CORS preflight (`OPTIONS` with `Origin` and `Access-Control-Request-Method`),
    * only while CORS is on: 204, granting `GET` with `Authorization` and `Accept` to an allowed
    * origin that asks for `GET`, and a bare 204 to anyone else (the browser then refuses the call).
    * Any other `OPTIONS` stays the gates' 405.
    */
  private def preflight(req: Request[IO], origin: Option[String]): Option[Response[IO]] =
    val requested = req.headers.get(ci"Access-Control-Request-Method").map(_.head.value)
    Option.when(
      cors.enabled && req.method == Method.OPTIONS && origin.isDefined && requested.isDefined
    ) {
      origin
        .flatMap(cors.allowOrigin)
        .filter(_ => requested.contains(RestCors.AllowMethods))
        .fold(Response[IO](Status.NoContent))(allowed =>
          Response[IO](Status.NoContent).putHeaders(
            Header.Raw(ci"Access-Control-Allow-Origin", allowed),
            Header.Raw(ci"Access-Control-Allow-Methods", RestCors.AllowMethods),
            Header.Raw(ci"Access-Control-Allow-Headers", RestCors.AllowHeaders),
            Header.Raw(ci"Access-Control-Max-Age", RestCors.MaxAgeSec.toString)
          )
        )
    }

  /** CORS on an edge response, while it is on: `Origin` merged into its `Vary` (every response, so
    * no cache serves one origin's answer to another; a preflight's also names
    * `Access-Control-Request-Method` and `Access-Control-Request-Headers`), and, when the request's
    * `Origin` is allowed, that origin and the exposed headers. A preflight answer carries its own
    * grant, or none (a method other than `GET`), never this one. `Access-Control-Allow-Credentials`
    * is never set.
    *
    * A client the throttle blocked gets its 429 on a preflight too, ahead of the preflight's
    * answer: a browser reads a preflight that is not a 2xx as a CORS failure, so the script sees an
    * opaque network error, not the 429 or its `Retry-After`. Intended: a blocked client costs
    * nothing, whatever it sends.
    */
  private def withCors(
      resp: Response[IO],
      origin: Option[String],
      isPreflight: Boolean
  ): Response[IO] =
    if !cors.enabled then resp
    else
      val vary   = resp.headers.get(ci"Vary").toList.flatMap(_.toList).map(_.value)
      val tokens = vary.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty)
      val merged =
        if tokens.exists(_.equalsIgnoreCase("Origin")) then tokens else tokens :+ "Origin"
      // A preflight's answer also depends on what it asked for: a cache must not hand the grant of
      // one method or header list to another.
      val asked =
        if isPreflight then
          List("Access-Control-Request-Method", "Access-Control-Request-Headers")
            .filterNot(n => merged.exists(_.equalsIgnoreCase(n)))
        else Nil
      val base = resp
        .removeHeader(ci"Vary")
        .putHeaders(Header.Raw(ci"Vary", (merged ++ asked).mkString(", ")))
      if isPreflight then base
      else
        origin
          .flatMap(cors.allowOrigin)
          .fold(base)(a =>
            base.putHeaders(
              Header.Raw(ci"Access-Control-Allow-Origin", a),
              Header.Raw(ci"Access-Control-Expose-Headers", RestCors.ExposeHeaders)
            )
          )

  /** The trailer fields a streamed answer left in its slot, if any, evaluated by Ember after the
    * last chunk.
    */
  private def withTrailers(resp: Response[IO], slot: RestTrailers): Response[IO] =
    slot.get.fold(resp)(fields =>
      resp.withTrailerHeaders(
        fields.map(hs => org.http4s.Headers(hs.map(h => Header.Raw(CIString(h.name), h.value))))
      )
    )

  private def respond(
      req: Request[IO],
      rid: String,
      trailers: RestTrailers,
      started: Long
  ): IO[Response[IO]] =
    (tapirRoutes <+> notFound(started)).orNotFound
      .run(req)
      .handleErrorWith { t =>
        logger.warn(s"rest [$rid] unhandled failure: ${t.getClass.getName}")
        answeredHere(
          error(Status.InternalServerError, "upstream_error", s"upstream error (request id $rid)"),
          started,
          NoRoute
        )
      }
      .map { resp =>
        // At most one TLS record per chunk (slices of the body, no copy): see WriteChunkBytes. A
        // page's share of the budget is given back once its body has been written, or its write
        // failed (a streamed body aborted). Once the writing begins the finalizer is registered,
        // so the budget's backstop for a body never pulled is stopped: a slow client keeps its
        // page counted to the end.
        val body = fs2.Stream.exec(pageBudget.pulled(rid)) ++
          resp.body.chunkLimit(WriteChunkBytes).unchunks
        withTrailers(
          decorate(resp, rid).withBodyStream(body.onFinalize(pageBudget.release(rid))),
          trailers
        )
      }
      .guaranteeCase {
        case cats.effect.Outcome.Succeeded(_) => IO.unit
        case _                                => pageBudget.release(rid)
      }

  /** Every request whose first path segment is `data`; None for any other. */
  val routes: HttpRoutes[IO] = Kleisli { (req: Request[IO]) =>
    if claims(req) then OptionT.liftF(serve(req)) else OptionT.none[IO, Response[IO]]
  }

object RestEdgeRoutes:

  /** Printed once per process when a request carries `X-Forwarded-For` from a peer outside
    * `QOD_DATA_EDGE_TRUSTED_PROXIES`.
    */
  val UntrustedForwardWarning: String =
    "WARNING: the REST data edge received X-Forwarded-For from a peer outside " +
      "QOD_DATA_EDGE_TRUSTED_PROXIES and ignored it: its failed-authentication throttle keyed the " +
      "request by that peer. If the peer is your reverse proxy or load balancer, every client " +
      "behind it shares one key, and one client's bad tokens block them all: add the proxy's own " +
      "addresses to QOD_DATA_EDGE_TRUSTED_PROXIES. If clients reach the edge directly, ignore " +
      "this. (Printed once per process.)"

  /** The first path segment the edge serves, `/data/...`. */
  val Prefix: String = "data"

  /** The largest chunk a response body reaches the socket in: one TLS record. fs2's TLS write
    * buffer grows to the largest chunk it is handed and never shrinks, for the connection's life,
    * so a page written as one chunk behind a TLS listener would leave each keep-alive connection
    * holding a page of heap that [[RestPageBudget]] does not count.
    */
  val WriteChunkBytes: Int = 16 * 1024

  /** Whether the edge answers `req`: its first path segment, read as the manager's API guard reads
    * it (leading empty segments dropped, percent-decoded), is [[Prefix]].
    */
  def claims(req: Request[IO]): Boolean =
    req.uri.path.segments.map(_.decoded()).dropWhile(_.isEmpty).headOption.contains(Prefix)

  /** The four routes bound to the handlers. */
  def serverEndpoints(h: RestEdgeHandlers): List[ServerEndpoint[RestEdgeEndpoints.Caps, IO]] =
    List(
      RestEdgeEndpoints.listSchemas.serverLogic { case (t, db, req) =>
        h.schemas(t, db, req).map(toTapir(req))
      },
      RestEdgeEndpoints.listTables.serverLogic { case (t, db, s, req) =>
        h.tables(t, db, s, req).map(toTapir(req))
      },
      RestEdgeEndpoints.describeTable.serverLogic { case (t, db, s, tb, req) =>
        h.table(t, db, s, tb, req).map(toTapir(req))
      },
      RestEdgeEndpoints.readRows.serverLogic { case (t, db, s, tb, req) =>
        h.rows(t, db, s, tb, req).map(toTapir(req))
      }
    )

  /** A buffered body goes out as the encoder's own bytes (wrapped, never copied), with their
    * `Content-Length`; a streamed one goes out chunked, its trailers handed to the routes through
    * the request's slot.
    */
  def toTapir(req: RestRequest)(
      out: Either[RestEdgeHandlers.Failure, RestOk]
  ): Either[RestEdgeEndpoints.Error, (List[sttp.model.Header], RestEdgeEndpoints.Body)] =
    out.map { ok =>
      ok.content match
        case RestBody.Buffered(bytes) =>
          (
            ok.headers :+ sttp.model.Header("Content-Length", bytes.length.toString),
            fs2.Stream.chunk(fs2.Chunk.byteBuffer(bytes.buffer))
          )
        case RestBody.Streamed(bytes, trailers, _) =>
          req.trailers.set(trailers)
          (ok.headers, bytes)
    }
