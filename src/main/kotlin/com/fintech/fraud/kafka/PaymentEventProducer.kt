package com.fintech.fraud.kafka

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.RiskDecision
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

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

    /** Fire-and-forget publish to `decisions`. Decisions now go through the transactional outbox instead. */
    fun publishDecision(decision: RiskDecision, customerKey: String) {
        send(props.topics.decisions, customerKey, decision)
    }

    /**
     * Blocking publish to `decisions` used by the outbox relay: waits up to [timeoutMs] for the broker
     * acknowledgement and throws if the send fails or times out, so the outbox row is only marked SENT
     * once Kafka has durably accepted the event.
     */
    fun publishDecisionSync(decision: RiskDecision, customerKey: String, timeoutMs: Long) {
        kafkaTemplate.send(props.topics.decisions, customerKey, decision).get(timeoutMs, TimeUnit.MILLISECONDS)
        log.debug("Published decision {} to {} (broker ack received)", decision.decisionId, props.topics.decisions)
    }

    private fun send(topic: String, key: String, value: Any) {
        kafkaTemplate.send(topic, key, value)
        log.debug("Published {} to {}", value.javaClass.simpleName, topic)
    }
}
