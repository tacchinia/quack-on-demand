package ai.starlake.quack.observability.metrics

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.{
  PrometheusConfig as MmPrometheusConfig,
  PrometheusMeterRegistry
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeUnit

class RestEdgeInstrumentsSpec extends AnyFlatSpec with Matchers:

  import RestEdgeInstruments.Rejection

  "RestEdgeInstruments" should "count requests by route, format and status, and time them" in {
    val reg = new SimpleMeterRegistry
    val ri  = new RestEdgeInstruments(reg)
    ri.request("rows", "json", 200, 5_000_000L)
    ri.request("rows", "json", 200, 15_000_000L)
    ri.request("rows", "none", 404, 1_000_000L)
    reg
      .counter("qod_data_edge_requests_total", "route", "rows", "format", "json", "status", "200")
      .count() shouldBe 2.0
    reg
      .counter("qod_data_edge_requests_total", "route", "rows", "format", "none", "status", "404")
      .count() shouldBe 1.0
    val t = reg.get("qod_data_edge_request_seconds").tags("route", "rows", "format", "json").timer()
    t.count() shouldBe 2L
    t.totalTime(TimeUnit.MILLISECONDS) shouldBe 20.0
  }

  it should "count rejections by reason and stream aborts by route and format" in {
    val reg = new SimpleMeterRegistry
    val ri  = new RestEdgeInstruments(reg)
    ri.rejection(Rejection.AuthFailures)
    ri.rejection(Rejection.ParquetCap)
    ri.rejection(Rejection.ParquetCap)
    ri.rejection(Rejection.EdgeBusy)
    ri.rejection(Rejection.UserCap)
    ri.streamAborted("rows", "arrow")
    def rejected(reason: String) =
      reg.counter("qod_data_edge_rejections_total", "reason", reason).count()
    rejected("auth_failures") shouldBe 1.0
    rejected("parquet_cap") shouldBe 2.0
    rejected("edge_busy") shouldBe 1.0
    rejected("user_cap") shouldBe 1.0
    reg
      .counter("qod_data_edge_stream_aborts_total", "route", "rows", "format", "arrow")
      .count() shouldBe 1.0
  }

  it should "keep every label in its fixed vocabulary, whatever it is handed" in {
    val reg = new SimpleMeterRegistry
    val ri  = new RestEdgeInstruments(reg)
    ri.request("/data/v1/tenant/acme/database/x/schemas", "text/csv", 200, 1L)
    ri.streamAborted("acme", "xml")
    reg
      .counter("qod_data_edge_requests_total", "route", "none", "format", "none", "status", "200")
      .count() shouldBe 1.0
    reg
      .counter("qod_data_edge_stream_aborts_total", "route", "none", "format", "none")
      .count() shouldBe 1.0
    Rejection.values.map(_.label).toSet shouldBe
      Set(
        "edge_busy",
        "auth_failures",
        "user_cap",
        "parquet_cap",
        "oidc_busy",
        "auth_unavailable"
      )
  }

  it should "export the duration in seconds with its fixed buckets on Prometheus" in {
    val prom = new PrometheusMeterRegistry(MmPrometheusConfig.DEFAULT)
    val ri   = new RestEdgeInstruments(prom)
    ri.request("rows", "arrow", 200, 2_000_000_000L)
    val scrape = prom.scrape()
    scrape should include("qod_data_edge_requests_total{")
    scrape should include("qod_data_edge_request_seconds_bucket{")
    scrape should include("qod_data_edge_request_seconds_count{")
    scrape should not include "qod_data_edge_request_seconds_seconds"
    // The 2.5 s bucket holds the 2 s answer; the 1 s one does not.
    val buckets = scrape.linesIterator
      .filter(_.startsWith("qod_data_edge_request_seconds_bucket{"))
      .toList
    buckets.size shouldBe RestEdgeInstruments.Buckets.size + 1
    buckets.find(_.contains("le=\"2.5\"")).map(_.trim.split(" ").last.toDouble) shouldBe Some(1.0)
    buckets.find(_.contains("le=\"1.0\"")).map(_.trim.split(" ").last.toDouble) shouldBe Some(0.0)
  }

  "noop" should "accept every call and register nowhere visible" in {
    RestEdgeInstruments.noop.request("rows", "json", 200, 1L)
    RestEdgeInstruments.noop.rejection(Rejection.EdgeBusy)
    RestEdgeInstruments.noop.streamAborted("rows", "arrow")
  }
