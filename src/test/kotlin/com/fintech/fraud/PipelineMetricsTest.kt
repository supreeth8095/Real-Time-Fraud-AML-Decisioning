package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.metrics.LatencySnapshot
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.service.DashboardSummary
import com.fintech.fraud.service.ManualReviewService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.time.Instant

class PipelineMetricsTest {

    private val registry = SimpleMeterRegistry()
    private val metrics = PipelineMetrics(registry)

    @Test
    fun `empty timer returns a zero snapshot`() {
        assertEquals(LatencySnapshot(), metrics.latencySnapshot())
        assertEquals(0.0, metrics.latencySnapshot().p99Ms)
        assertEquals(10_000, metrics.latencySnapshot().slaMs)
    }

    @Test
    fun `records durations and reports accurate p50 p95 p99 max and count`() {
        (1..100).forEach { metrics.recordEndToEnd(Duration.ofMillis(it * 10L)) } // 10 ms .. 1000 ms
        val s = metrics.latencySnapshot()

        assertEquals(100, s.count)
        assertEquals(500.0, s.p50Ms, 25.0, "p50=${s.p50Ms}")
        assertEquals(950.0, s.p95Ms, 40.0, "p95=${s.p95Ms}")
        assertEquals(990.0, s.p99Ms, 40.0, "p99=${s.p99Ms}")
        assertEquals(1000.0, s.maxMs)
        assertTrue(s.p50Ms <= s.p95Ms && s.p95Ms <= s.p99Ms && s.p99Ms <= s.maxMs)
        // rounded to 1 decimal place
        listOf(s.p50Ms, s.p95Ms, s.p99Ms, s.maxMs).forEach { assertEquals(it, Math.round(it * 10) / 10.0) }
    }

    @Test
    fun `end-to-end latency is measured from initiation and clamped at zero`() {
        val now = Instant.parse("2026-12-17T10:00:00Z")
        assertEquals(Duration.ofMillis(1234), metrics.recordEndToEnd(now.minusMillis(1234), now))
        // initiation in the "future" (clock skew / re-based replay) is clamped to 0
        assertEquals(Duration.ZERO, metrics.recordEndToEnd(now.plusSeconds(5), now))

        val timer = registry.get(PipelineMetrics.E2E_LATENCY).timer()
        assertEquals(2, timer.count())
        assertEquals(1234.0, timer.max(java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `rule evaluation latency is recorded on its own timer and passes the result through`() {
        val result = metrics.timeRuleEvaluation { "evaluated" }
        assertEquals("evaluated", result)
        assertEquals(1, registry.get(PipelineMetrics.RULES_LATENCY).timer().count())
        assertEquals(0, registry.get(PipelineMetrics.E2E_LATENCY).timer().count())
    }

    @Test
    fun `prometheus scrape exposes histogram buckets, SLO buckets and quantiles`() {
        val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val m = PipelineMetrics(prometheus)
        m.recordEndToEnd(Duration.ofMillis(120))
        m.timeRuleEvaluation { 42 }
        val scrape = prometheus.scrape()
        val dbg = scrape.lines().filter { it.contains("fraud_") }.take(60).joinToString("\n")

        assertTrue(scrape.contains("fraud_decision_e2e_latency_seconds_bucket"), scrape.take(500))
        assertTrue(scrape.contains("le=\"10.0\""), dbg)
        assertTrue(scrape.contains("fraud_decision_e2e_latency_seconds_count 1"), dbg)
        assertTrue(scrape.contains("fraud_rules_eval_latency_seconds"))
    }

    @Test
    fun `admin summary includes the latency object alongside existing fields`() {
        (1..20).forEach { metrics.recordEndToEnd(Duration.ofMillis(it * 5L)) }
        val reviewService = mock(ManualReviewService::class.java)
        `when`(reviewService.summary()).thenReturn(
            DashboardSummary(
                total = 20, approved = 15, stepUp = 3, hold = 1, rejected = 1,
                manuallyApproved = 0, manuallyRejected = 0, pendingReview = 4,
                avgRiskScore = 12.5, avgLatencyMs = 52,
            ),
        )
        val mvc = MockMvcBuilders.standaloneSetup(AdminDashboardController(reviewService, metrics)).build()

        mvc.perform(get("/api/admin/summary"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(20))
            .andExpect(jsonPath("$.avgLatencyMs").value(52))
            .andExpect(jsonPath("$.latency.count").value(20))
            .andExpect(jsonPath("$.latency.p50Ms").isNumber)
            .andExpect(jsonPath("$.latency.p95Ms").isNumber)
            .andExpect(jsonPath("$.latency.p99Ms").isNumber)
            .andExpect(jsonPath("$.latency.maxMs").value(100.0))
            .andExpect(jsonPath("$.latency.slaMs").value(10000))
    }
}
