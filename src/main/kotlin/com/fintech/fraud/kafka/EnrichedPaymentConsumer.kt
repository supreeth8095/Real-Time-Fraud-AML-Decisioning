package com.fintech.fraud.kafka

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.service.DecisionService
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component
import java.time.Instant

/** Stage 2: consumes `payments.enriched`, scores and decides, and records end-to-end latency. */
@Component
class EnrichedPaymentConsumer(
    private val decisionService: DecisionService,
    private val pipelineMetrics: PipelineMetrics,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(
        topics = ["\${fraud.engine.topics.enriched}"],
        groupId = "\${spring.kafka.consumer.group-id}",
    )
    fun onEnrichedPayment(enriched: EnrichedPayment) {
        log.info("Received enriched payment {}", enriched.payment.paymentId)
        decisionService.decide(enriched)
        // payment initiation -> decision completed (clamped at 0 for clock skew / re-based replay timestamps)
        val latency = pipelineMetrics.recordEndToEnd(enriched.payment.initiatedAt, Instant.now())
        log.debug("End-to-end decision latency for {}: {} ms", enriched.payment.paymentId, latency.toMillis())
    }
}
