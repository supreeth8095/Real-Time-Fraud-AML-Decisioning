package com.fintech.fraud.service

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryRepository
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.RuleEngine
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant

/**
 * Stage 2 of the pipeline: payments.enriched -> idempotency check -> score -> decide ->
 * audit + append-only history + outbox (all in one DB transaction).
 * The decisions event is published to Kafka afterwards by OutboxRelay.
 */
@Service
class DecisionService(
    private val ruleEngine: RuleEngine,
    private val auditRepository: DecisionAuditRepository,
    private val outboxService: OutboxService,
    private val props: FraudEngineProperties,
    /** Optional so unit tests can build the service without a MeterRegistry. */
    private val pipelineMetrics: PipelineMetrics? = null,
    /** Optional so existing unit tests can build the service without the history repository. */
    private val historyRepository: DecisionAuditHistoryRepository? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun decide(enriched: EnrichedPayment): RiskDecision {
        // Idempotent consumer boundary: under Kafka at-least-once delivery, skip redelivered payments
        // that already have a persisted decision so we never duplicate audit rows or outbox events.
        val existing = auditRepository.findByPaymentId(enriched.payment.paymentId)
            .maxWithOrNull(compareBy<DecisionAuditEntity> { it.decidedAt }.thenBy { it.id ?: Long.MIN_VALUE })
        if (existing != null) {
            log.info(
                "Skipping redelivered payment {} (decision {} already exists with action={})",
                enriched.payment.paymentId, existing.decisionId, existing.action,
            )
            return existing.toRiskDecision()
        }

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

        // Transactional outbox: audit row + append-only history row + outbox row commit atomically.
        persistAudit(decision, enriched.payment)
        historyRepository?.save(DecisionAuditHistoryEntity.autoDecision(decision))
        outboxService.enqueueDecision(decision, enriched.payment.debtorCustomerId)
        log.info("Decision {} for payment {}: score={}", action, decision.paymentId, decision.riskScore)
        return decision
    }

    /** Maps score bands and hard stops to a [DecisionAction]. */
    fun mapToAction(evaluation: RuleEvaluationResult): DecisionAction {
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
        auditRepository.save(DecisionAuditEntity.from(decision, payment))
    }

    private fun DecisionAuditEntity.toRiskDecision(): RiskDecision = RiskDecision(
        decisionId = decisionId,
        paymentId = paymentId,
        endToEndId = endToEndId ?: paymentId.toString(),
        action = action,
        riskScore = riskScore,
        reasonCodes = reasonCodeList().mapNotNull { runCatching { ReasonCode.valueOf(it) }.getOrNull() },
        decidedAt = decidedAt,
        latencyMs = latencyMs,
    )
}
