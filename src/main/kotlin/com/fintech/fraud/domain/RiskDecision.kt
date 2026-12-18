package com.fintech.fraud.domain

import java.time.Instant
import java.util.UUID

/** Outcome of a single rule. */
data class RuleHit(
    val ruleName: String,
    val category: RuleCategory,
    val triggered: Boolean,
    val scoreContribution: Int,
    val reasonCode: ReasonCode? = null,
    /** When true the decision is forced to REJECT/HOLD regardless of the aggregate score. */
    val hardStop: Boolean = false,
    val details: String? = null,
)

/** Aggregated output of the rule engine. */
data class RuleEvaluationResult(
    val hits: List<RuleHit>,
    val riskScore: Int,
    val reasonCodes: List<ReasonCode>,
    val hardStop: Boolean,
) {
    val triggeredHits: List<RuleHit> get() = hits.filter { it.triggered }
}

/** Final decision published on `decisions` and persisted to the audit trail. */
data class RiskDecision(
    val decisionId: UUID = UUID.randomUUID(),
    val paymentId: UUID,
    val endToEndId: String,
    val action: DecisionAction,
    val riskScore: Int,
    val reasonCodes: List<ReasonCode>,
    val ruleHits: List<RuleHit> = emptyList(),
    val decidedAt: Instant = Instant.now(),
    /** Time from payment initiation to decision, for SLA monitoring (SEPA Instant: 10s end to end). */
    val latencyMs: Long? = null,
)
