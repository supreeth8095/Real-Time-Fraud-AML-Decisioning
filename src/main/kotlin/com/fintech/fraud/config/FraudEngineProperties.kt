package com.fintech.fraud.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigDecimal

/** Typed binding of the `fraud.engine.*` configuration in application.yml. */
@ConfigurationProperties(prefix = "fraud.engine")
data class FraudEngineProperties(
    val topics: Topics = Topics(),
    val thresholds: Thresholds = Thresholds(),
    val velocity: Velocity = Velocity(),
    val mule: Mule = Mule(),
    val rules: Rules = Rules(),
) {
    data class Topics(
        val raw: String = "payments.raw",
        val enriched: String = "payments.enriched",
        val decisions: String = "decisions",
    )

    /** Score bands: < stepUp -> APPROVE, >= stepUp -> STEP_UP, >= hold -> HOLD, >= reject -> REJECT. */
    data class Thresholds(
        val stepUp: Int = 30,
        val hold: Int = 60,
        val reject: Int = 85,
    )

    data class Velocity(
        val windowSeconds: Long = 300,
        val maxCount: Long = 5,
        val maxAmount: BigDecimal = BigDecimal("10000.00"),
    )

    data class Mule(
        /** Sliding window for receiver fan-in tracking (default 24h = 86400s). */
        val windowSeconds: Long = 86_400,
        /** Distinct unrelated senders within the window that flags live fan-in mule behaviour. */
        val fanInThreshold: Int = 5,
    )

    data class Rules(
        /** z-score above which an amount is treated as anomalous vs the customer baseline. */
        val amountZScoreThreshold: Double = 3.0,
        /** Similarity (0.0-1.0) above which a beneficiary name is treated as a sanctions match. */
        val sanctionsSimilarityThreshold: Double = 0.85,
        /** Per-rule SLA timeout in milliseconds when executing rules in parallel on virtual threads. */
        val perRuleTimeoutMs: Long = 150,
    )
}
