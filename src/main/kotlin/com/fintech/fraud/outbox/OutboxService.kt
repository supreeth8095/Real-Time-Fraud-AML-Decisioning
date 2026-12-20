package com.fintech.fraud.outbox

import com.fasterxml.jackson.databind.ObjectMapper
import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.RiskDecision
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * Writes decision events into the transactional outbox instead of publishing to Kafka directly.
 * [enqueueDecision] joins the caller's transaction (DecisionService.decide / ManualReviewService.review),
 * so the `decision_audit` change and the outbox row commit or roll back together.
 */
@Service
class OutboxService(
    private val repository: OutboxEventRepository,
    private val objectMapper: ObjectMapper,
    private val props: FraudEngineProperties,
    private val clock: Clock = Clock.systemUTC(),
) {

    @Transactional(propagation = Propagation.REQUIRED)
    fun enqueueDecision(decision: RiskDecision, customerKey: String): OutboxEventEntity {
        val now = clock.instant()
        return repository.save(
            OutboxEventEntity(
                aggregateType = OutboxEventEntity.AGGREGATE_PAYMENT_DECISION,
                aggregateId = decision.paymentId.toString(),
                topic = props.topics.decisions,
                messageKey = customerKey,
                payload = objectMapper.writeValueAsString(decision),
                status = OutboxStatus.PENDING,
                attempts = 0,
                nextAttemptAt = now,
                createdAt = now,
            ),
        )
    }

    fun countPending(): Long = repository.countByStatus(OutboxStatus.PENDING)

    fun countFailed(): Long = repository.countByStatus(OutboxStatus.FAILED)
}
