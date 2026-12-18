package com.fintech.fraud.service

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.RuleEngine
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant

/**
 * Stage 2 of the pipeline: payments.enriched -> score -> decide -> audit -> decisions.
 */
@Service
class DecisionService(
    private val ruleEngine: RuleEngine,
    private val auditRepository: DecisionAuditRepository,
    private val producer: PaymentEventProducer,
    private val props: FraudEngineProperties,
    /** Optional so unit tests can build the service without a MeterRegistry. */
    private val pipelineMetrics: PipelineMetrics? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun decide(enriched: EnrichedPayment): RiskDecision {
        val evaluation = pipelineMetrics?.timeRuleEvaluation { ruleEngine.evaluate(enriched) }
            ?: ruleEngine.evaluate(enriched)
        val action = mapToAction(evaluation)

        val decision = RiskDecision(
            paymentId = enriched.payment.paymentId,
            endToEndId = enriched.payment.endToEndId,
            action = action,
            riskScore = evaluation.riskScore,
            reasonCodes = evaluation.reasonCodes,
            ruleHits = evaluation.triggeredHits,
            latencyMs = Duration.between(enriched.payment.initiatedAt, Instant.now()).toMillis().coerceAtLeast(0),
        )

        persistAudit(decision, enriched.payment)
        producer.publishDecision(decision, enriched.payment.debtorCustomerId)
        log.info("Decision {} for payment {}: score={}", action, decision.paymentId, decision.riskScore)
        return decision
    }

    /** Maps score bands and hard stops to a [DecisionAction]. */
    fun mapToAction(evaluation: RuleEvaluationResult): DecisionAction {
        // TODO: sanctions hard stop -> REJECT; other hard stops / rule errors may map to HOLD.
        if (evaluation.hardStop) return DecisionAction.REJECT
        val t = props.thresholds
        val score = evaluation.riskScore
        return when {
            score >= t.reject -> DecisionAction.REJECT
            score >= t.hold -> DecisionAction.HOLD
            score >= t.stepUp -> DecisionAction.STEP_UP
            else -> DecisionAction.APPROVE
        }
    }

    private fun persistAudit(decision: RiskDecision, payment: Payment) {
        // TODO: make audit + publish atomic (transactional outbox) and handle duplicates idempotently.
        auditRepository.save(DecisionAuditEntity.from(decision, payment))
    }
}
