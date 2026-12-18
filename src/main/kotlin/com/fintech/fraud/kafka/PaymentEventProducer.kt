package com.fintech.fraud.kafka

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.RiskDecision
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component

/**
 * Publishes pipeline events. Messages are keyed by debtor customer id so all payments of one
 * customer land on the same partition and are processed in order (important for velocity checks).
 */
@Component
class PaymentEventProducer(
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val props: FraudEngineProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Entry point used by a REST simulator / upstream adapter to feed `payments.raw`. */
    fun publishRaw(payment: Payment) {
        send(props.topics.raw, payment.debtorCustomerId, payment)
    }

    fun publishEnriched(enriched: EnrichedPayment) {
        send(props.topics.enriched, enriched.payment.debtorCustomerId, enriched)
    }

    fun publishDecision(decision: RiskDecision, customerKey: String) {
        send(props.topics.decisions, customerKey, decision)
    }

    private fun send(topic: String, key: String, value: Any) {
        // TODO: handle send failures (callback / retry / outbox) instead of fire-and-forget.
        kafkaTemplate.send(topic, key, value)
        log.debug("Published {} to {}", value.javaClass.simpleName, topic)
    }
}
