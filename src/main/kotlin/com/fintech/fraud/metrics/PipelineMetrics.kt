package com.fintech.fraud.metrics

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/** Rolling decision-latency percentiles for the ops dashboard (milliseconds, 1 decimal). */
data class LatencySnapshot(
    val p50Ms: Double = 0.0,
    val p95Ms: Double = 0.0,
    val p99Ms: Double = 0.0,
    val maxMs: Double = 0.0,
    val count: Long = 0,
    /** SEPA Instant end-to-end budget the percentiles are compared against. */
    val slaMs: Long = PipelineMetrics.SEPA_INSTANT_SLA_MS,
) {
    companion object {
        val EMPTY = LatencySnapshot()
    }
}

/**
 * Micrometer timers for the decision pipeline, exported on /actuator/prometheus:
 * - `fraud.decision.e2e.latency`: payment initiation -> decision completed (payments.raw -> payments.enriched -> decisions)
 * - `fraud.rules.eval.latency`: rule engine evaluation only
 *
 * Both publish client-side p50/p95/p99 (rolling ~2 minute window, Micrometer default), a percentile histogram
 * (for histogram_quantile() in Prometheus) and SLO buckets.
 */
@Component
class PipelineMetrics(registry: MeterRegistry) {

    val endToEndTimer: Timer = Timer.builder(E2E_LATENCY)
        .description("End-to-end payment decision latency (initiation to decision)")
        .publishPercentiles(0.5, 0.95, 0.99)
        .publishPercentileHistogram()
        .serviceLevelObjectives(*E2E_SLOS)
        .minimumExpectedValue(Duration.ofMillis(1))
        .maximumExpectedValue(Duration.ofSeconds(60))
        .register(registry)

    val ruleEvaluationTimer: Timer = Timer.builder(RULES_LATENCY)
        .description("Fraud rule engine evaluation latency")
        .publishPercentiles(0.5, 0.95, 0.99)
        .publishPercentileHistogram()
        .serviceLevelObjectives(*RULE_SLOS)
        .minimumExpectedValue(Duration.ofNanos(100_000))
        .maximumExpectedValue(Duration.ofSeconds(10))
        .register(registry)

    /** Records initiation -> completion, clamped at 0 (clock skew or re-based replay timestamps). */
    fun recordEndToEnd(initiatedAt: Instant, completedAt: Instant = Instant.now()): Duration {
        val latency = Duration.between(initiatedAt, completedAt).let { if (it.isNegative) Duration.ZERO else it }
        endToEndTimer.record(latency)
        return latency
    }

    fun recordEndToEnd(latency: Duration) {
        endToEndTimer.record(if (latency.isNegative) Duration.ZERO else latency)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> timeRuleEvaluation(block: () -> T): T = ruleEvaluationTimer.record(Supplier { block() }) as T

    fun latencySnapshot(): LatencySnapshot = snapshotOf(endToEndTimer)

    fun ruleEvaluationSnapshot(): LatencySnapshot = snapshotOf(ruleEvaluationTimer)

    private fun snapshotOf(timer: Timer): LatencySnapshot {
        val count = timer.count()
        if (count == 0L) return LatencySnapshot.EMPTY
        val percentiles = timer.takeSnapshot().percentileValues()
        fun p(q: Double): Double =
            percentiles.firstOrNull { kotlin.math.abs(it.percentile() - q) < 1e-9 }?.value(TimeUnit.MILLISECONDS) ?: 0.0
        val max = timer.max(TimeUnit.MILLISECONDS)
        // Histogram percentiles are bucket approximations; never report a percentile above the observed max.
        fun bounded(q: Double): Double = if (max > 0) minOf(p(q), max) else p(q)
        return LatencySnapshot(
            p50Ms = round1(bounded(0.5)),
            p95Ms = round1(bounded(0.95)),
            p99Ms = round1(bounded(0.99)),
            maxMs = round1(max),
            count = count,
        )
    }

    companion object {
        const val E2E_LATENCY = "fraud.decision.e2e.latency"
        const val RULES_LATENCY = "fraud.rules.eval.latency"
        const val SEPA_INSTANT_SLA_MS = 10_000L

        private val E2E_SLOS = longArrayOf(50, 100, 250, 500, 1_000, 5_000, 10_000).map { Duration.ofMillis(it) }.toTypedArray()
        private val RULE_SLOS = longArrayOf(1, 5, 10, 25, 50, 100).map { Duration.ofMillis(it) }.toTypedArray()

        fun round1(value: Double): Double = if (value.isNaN() || value.isInfinite()) 0.0 else Math.round(value * 10.0) / 10.0
    }
}
