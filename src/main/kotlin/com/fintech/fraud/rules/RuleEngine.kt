package com.fintech.fraud.rules

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.domain.RuleHit
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Runs every registered [FraudRule] and aggregates the hits into a 0-100 risk score
 * plus the list of triggered reason codes.
 */
@Component
class RuleEngine(private val rules: List<FraudRule>) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun evaluate(payment: EnrichedPayment): RuleEvaluationResult {
        // TODO: run rules in parallel (coroutines) within a latency budget; add per-rule metrics.
        val hits: List<RuleHit> = rules.map { rule ->
            try {
                rule.evaluate(payment)
            } catch (ex: Exception) {
                log.error("Rule {} failed for payment {}", rule.name, payment.payment.paymentId, ex)
                RuleHit(
                    ruleName = rule.name,
                    category = rule.category,
                    triggered = true,
                    scoreContribution = 0,
                    reasonCode = ReasonCode.RULE_EVALUATION_ERROR,
                    details = ex.message,
                )
            }
        }

        // TODO: weighted scoring / ML model score blending.
        val score = hits.filter { it.triggered }.sumOf { it.scoreContribution }.coerceIn(0, 100)
        val reasons = hits.filter { it.triggered }.mapNotNull { it.reasonCode }.distinct()

        return RuleEvaluationResult(
            hits = hits,
            riskScore = score,
            reasonCodes = reasons,
            hardStop = hits.any { it.hardStop },
        )
    }
}
