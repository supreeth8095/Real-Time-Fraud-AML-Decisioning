package com.fintech.fraud.outbox

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component

/**
 * Outbox gauges on /actuator/prometheus:
 * - `fraud.outbox.events{status="pending"}`: decision events waiting to be published to Kafka
 * - `fraud.outbox.events{status="failed"}`: events that exhausted all relay retries
 */
@Component
class OutboxMetrics(
    registry: MeterRegistry,
    repository: OutboxEventRepository,
) {
    init {
        gauge(registry, repository, OutboxStatus.PENDING, "pending")
        gauge(registry, repository, OutboxStatus.FAILED, "failed")
        gauge(registry, repository, OutboxStatus.SENT, "sent")
    }

    private fun gauge(registry: MeterRegistry, repository: OutboxEventRepository, status: OutboxStatus, tag: String) {
        Gauge.builder(OUTBOX_EVENTS, repository) { repo ->
            runCatching { repo.countByStatus(status).toDouble() }.getOrDefault(0.0)
        }
            .tag("status", tag)
            .description("Transactional outbox events by status")
            .strongReference(true)
            .register(registry)
    }

    companion object {
        const val OUTBOX_EVENTS = "fraud.outbox.events"
    }
}
