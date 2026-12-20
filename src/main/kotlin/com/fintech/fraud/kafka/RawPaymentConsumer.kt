package com.fintech.fraud.kafka

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.velocity.PayeeFanInTracker
import com.fintech.fraud.velocity.VelocityTracker
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component

/**
 * Stage 1: consumes `payments.raw`, checks idempotency, records the payment in the live Redis
 * velocity and receiver fan-in sliding windows, and hands it to the enrichment stage.
 */
@Component
class RawPaymentConsumer(
    private val enrichmentService: EnrichmentService,
    private val velocityTracker: VelocityTracker,
    private val payeeFanInTracker: PayeeFanInTracker? = null,
    private val auditRepository: DecisionAuditRepository? = null,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(
        topics = ["\${fraud.engine.topics.raw}"],
        groupId = "\${spring.kafka.consumer.group-id}",
    )
    fun onRawPayment(payment: Payment) {
        log.info("Received raw payment {} for customer {}", payment.paymentId, payment.debtorCustomerId)
        if (auditRepository?.existsByPaymentId(payment.paymentId) == true) {
            log.info("Skipping redelivered raw payment {} (already decided)", payment.paymentId)
            return
        }
        // Redis ZSET members are keyed by paymentId (velocity) and debtorCustomerId (fan-in), so redelivery is safe.
        val velocity = velocityTracker.recordAndSnapshot(payment) // never throws: falls back to in-memory window
        val liveInboundSenders = payeeFanInTracker?.recordAndCountDistinctSenders(payment) ?: 0
        log.debug(
            "Velocity for {}: count={}, total={}, payeeFanIn={}",
            payment.debtorCustomerId, velocity.paymentCount, velocity.totalAmount, liveInboundSenders,
        )
        enrichmentService.enrichAndPublish(payment, velocity, liveInboundSenders)
    }
}
