package ai.starlake.quack.observability.metrics

import io.micrometer.core.instrument.{MeterRegistry, Timer}

import java.time.Duration

/** Meters of the REST data edge (`/data/v1`), one instance per manager, registered on the manager's
  * Micrometer composite so they appear on `/metrics` next to the statement, OPA and authorization
  * meters:
  *
  *   - `qod_data_edge_requests_total{route,format,status}`: every answer the edge gives, once;
  *   - `qod_data_edge_request_seconds{route,format}`: the time to the FULL answer, a streamed body
  *     included (recorded when the stream ends, or when a body that never started is released);
  *   - `qod_data_edge_rejections_total{reason}`: what the edge's own limits turned away (see
  *     [[RestEdgeInstruments.Rejection]]);
  *   - `qod_data_edge_stream_aborts_total{route,format}`: streamed bodies (Arrow, Parquet) that did
  *     not end cleanly: cut by an error or a cap after their first byte, abandoned by their client
  *     mid-way, or released without ever starting. Their request is still counted once, as a 200.
  *
  * Every label comes from a fixed vocabulary: the route is its template's name (`schemas`,
  * `tables`, `table`, `rows`; `preflight` for a CORS preflight and `none` for anything the edge
  * answered without a route: a gate, the in-flight cap, an unknown path), the format the negotiated
  * one (`json`, `csv`, `arrow`, `parquet`, `none` for an answer that is not a 200 body), the status
  * the HTTP code. A value outside the vocabulary is recorded as `none`. No concrete path, tenant,
  * parameter, principal or client is ever a label, so cardinality stays bounded whatever the
  * traffic; there is no tenant label because a tenant is a path segment any anonymous client
  * chooses, and the edge answers unauthenticated requests too.
  *
  * The duration is a timer with fixed buckets from 5 ms to 10 minutes (`maxStreamSec`'s default),
  * as `qod_opa_request_seconds` is a timer: exported in seconds (`_bucket`, `_count`, `_sum`,
  * `_max`). Fixed service-level buckets rather than a percentile histogram keep each series at a
  * known size.
  */
final class RestEdgeInstruments(registry: MeterRegistry):
  import RestEdgeInstruments.*

  private val timers = new java.util.concurrent.ConcurrentHashMap[(String, String), Timer]()

  /** One answer: its route and format (each from the fixed vocabulary), its HTTP status and how
    * long it took, from the edge's first look at the request to the end of its body.
    */
  def request(route: String, format: String, status: Int, durationNanos: Long): Unit =
    val r = known(route, Routes)
    val f = known(format, Formats)
    registry
      .counter("qod_data_edge_requests_total", "route", r, "format", f, "status", status.toString)
      .increment()
    timers
      .computeIfAbsent(
        (r, f),
        _ =>
          Timer
            .builder("qod_data_edge_request_seconds")
            .tag("route", r)
            .tag("format", f)
            .serviceLevelObjectives(Buckets*)
            .register(registry)
      )
      .record(Duration.ofNanos(durationNanos.max(0L)))

  /** A request one of the edge's limits turned away. */
  def rejection(reason: Rejection): Unit =
    registry.counter("qod_data_edge_rejections_total", "reason", reason.label).increment()

  /** A streamed body that did not end cleanly. */
  def streamAborted(route: String, format: String): Unit =
    registry
      .counter(
        "qod_data_edge_stream_aborts_total",
        "route",
        known(route, Routes),
        "format",
        known(format, Formats)
      )
      .increment()

object RestEdgeInstruments:

  /** Route name of anything the edge answered without a route. */
  val NoRoute = "none"

  /** Route name of a CORS preflight, answered ahead of the routes. */
  val Preflight = "preflight"

  /** Format of an answer that is not a 200 body. */
  val NoFormat = "none"

  /** The route labels: the four templates' names, a preflight, and none. */
  val Routes: Set[String] = Set("schemas", "tables", "table", "rows", Preflight, NoRoute)

  /** The format labels: the four formats and none. */
  val Formats: Set[String] = Set("json", "csv", "arrow", "parquet", NoFormat)

  /** Why the edge turned a request away, as `qod_data_edge_rejections_total{reason}`:
    *   - `edge_busy`: the 503 of a full edge, its in-flight cap or its page budget;
    *   - `auth_failures`: the 429 of a client blocked for repeated failed authentications;
    *   - `user_cap`: the 429 of a principal at its own concurrency cap;
    *   - `parquet_cap`: the 429 of a Parquet body over its caps (one per principal, and
    *     `maxConcurrentParquet` for the edge);
    *   - `oidc_busy`: the 503 `auth_unavailable` of a bearer JWT whose tenant already has
    *     `maxOidcVerificationsPerTenant` verifications running (its identity provider is slow).
    */
  enum Rejection(val label: String):
    case EdgeBusy     extends Rejection("edge_busy")
    case AuthFailures extends Rejection("auth_failures")
    case UserCap      extends Rejection("user_cap")
    case ParquetCap   extends Rejection("parquet_cap")
    case OidcBusy     extends Rejection("oidc_busy")
    // A tenant's identity provider could not judge a token (its key set unreachable): the 503
    // that says an outage is the provider's, not the edge's.
    case AuthUnavailable extends Rejection("auth_unavailable")

  /** The duration buckets' upper bounds: a listing takes milliseconds, a streamed page up to
    * `maxStreamSec`.
    */
  val Buckets: Seq[Duration] =
    Seq(5L, 10L, 25L, 50L, 100L, 250L, 500L, 1000L, 2500L, 5000L, 10000L, 30000L, 60000L, 120000L,
      300000L, 600000L).map(Duration.ofMillis)

  private def known(label: String, vocabulary: Set[String]): String =
    if vocabulary.contains(label) then label else NoRoute

  /** No-op twin backed by an empty CompositeMeterRegistry, as AuthzInstruments.noop. */
  val noop: RestEdgeInstruments =
    new RestEdgeInstruments(new io.micrometer.core.instrument.composite.CompositeMeterRegistry())
