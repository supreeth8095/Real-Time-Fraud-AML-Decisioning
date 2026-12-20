package com.fintech.fraud.outbox

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

enum class OutboxStatus { PENDING, SENT, FAILED }

/**
 * Transactional outbox row. Written in the same database transaction as the `decision_audit` row,
 * then published to Kafka by [OutboxRelay] once the broker acknowledges the send.
 * The table is created by `ddl-auto: update`; all non-null columns are always written by the app.
 */
@Entity
@Table(
    name = "outbox_events",
    indexes = [
        Index(name = "idx_outbox_status_next_attempt", columnList = "status, next_attempt_at"),
        Index(name = "idx_outbox_aggregate_id", columnList = "aggregate_id"),
    ],
)
class OutboxEventEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "event_id", nullable = false, unique = true)
    var eventId: UUID = UUID.randomUUID(),

    @Column(name = "aggregate_type", nullable = false, length = 64)
    var aggregateType: String = AGGREGATE_PAYMENT_DECISION,

    /** paymentId of the decision this event belongs to. */
    @Column(name = "aggregate_id", nullable = false, length = 64)
    var aggregateId: String = "",

    @Column(name = "topic", nullable = false, length = 128)
    var topic: String = "",

    /** Kafka message key (debtor customer id) so per-customer ordering is preserved. */
    @Column(name = "message_key", nullable = false, length = 128)
    var messageKey: String = "",

    /** JSON serialisation of the [com.fintech.fraud.domain.RiskDecision]. */
    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    var payload: String = "",

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    var status: OutboxStatus = OutboxStatus.PENDING,

    @Column(name = "attempts", nullable = false)
    var attempts: Int = 0,

    @Column(name = "next_attempt_at", nullable = false)
    var nextAttemptAt: Instant = Instant.now(),

    @Column(name = "last_error", length = 512)
    var lastError: String? = null,

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.now(),

    @Column(name = "sent_at")
    var sentAt: Instant? = null,
) {
    companion object {
        const val AGGREGATE_PAYMENT_DECISION = "PAYMENT_DECISION"
    }
}
