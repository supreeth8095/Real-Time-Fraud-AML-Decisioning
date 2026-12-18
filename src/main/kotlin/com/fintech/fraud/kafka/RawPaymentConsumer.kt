package com.fintech.fraud.kafka

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.velocity.VelocityTracker
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component

/**
 * Stage 1: consumes `payments.raw`, records the payment in the live Redis sliding window
 * and hands it (with the live velocity snapshot) to the enrichment stage.
 */
@Component
class RawPaymentConsumer(
    private val enrichmentService: EnrichmentService,
    private val velocityTracker: VelocityTracker,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(
        topics = ["\${fraud.engine.topics.raw}"],
        groupId = "\${spring.kafka.consumer.group-id}",
    )
    fun onRawPayment(payment: Payment) {
        log.info("Received raw payment {} for customer {}", payment.paymentId, payment.debtorCustomerId)
        // TODO: idempotency check on paymentId before enriching (at-least-once delivery).
        // Redis ZSET members are keyed by paymentId, so a redelivered payment is not double-counted.
        val velocity = velocityTracker.recordAndSnapshot(payment) // never throws: falls back to in-memory window
        log.debug("Velocity for {}: count={}, total={}", payment.debtorCustomerId, velocity.paymentCount, velocity.totalAmount)
        enrichmentService.enrichAndPublish(payment, velocity)
    }
}
