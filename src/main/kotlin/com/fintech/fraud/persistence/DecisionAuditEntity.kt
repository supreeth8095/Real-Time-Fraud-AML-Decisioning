package com.fintech.fraud.persistence

import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.RiskDecision
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Review status values stored in [DecisionAuditEntity.reviewStatus]. */
object ReviewStatus {
    const val AUTO = "AUTO"
    const val MANUALLY_APPROVED = "MANUALLY_APPROVED"
    const val MANUALLY_REJECTED = "MANUALLY_REJECTED"
}

/**
 * Audit record of every decision, for dispute handling, regulatory evidence and the ops dashboard.
 * All columns added for the dashboard are nullable (or carry a DB default) so that
 * `ddl-auto: update` can add them to an existing table that already contains rows.
 */
@Entity
@Table(
    name = "decision_audit",
    indexes = [Index(name = "idx_decision_audit_payment_id", columnList = "payment_id")],
)
class DecisionAuditEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "decision_id", nullable = false, unique = true)
    var decisionId: UUID = UUID.randomUUID(),

    @Column(name = "payment_id", nullable = false)
    var paymentId: UUID = UUID.randomUUID(),

    @Column(name = "end_to_end_id")
    var endToEndId: String? = null,

    /** Current effective action (changes when an analyst manually approves or rejects). */
    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, length = 16)
    var action: DecisionAction = DecisionAction.APPROVE,

    @Column(name = "risk_score", nullable = false)
    var riskScore: Int = 0,

    /** Comma-separated ReasonCode names. TODO: move to JSONB or a child table. */
    @Column(name = "reason_codes", length = 512)
    var reasonCodes: String? = null,

    @Column(name = "latency_ms")
    var latencyMs: Long? = null,

    @Column(name = "decided_at", nullable = false)
    var decidedAt: Instant = Instant.now(),

    // ---- payment summary (dashboard) ----
    @Column(name = "debtor_customer_id", length = 64)
    var debtorCustomerId: String? = null,

    @Column(name = "creditor_name", length = 140)
    var creditorName: String? = null,

    @Column(name = "creditor_iban", length = 64)
    var creditorIban: String? = null,

    @Column(name = "amount", precision = 19, scale = 4)
    var amount: BigDecimal? = null,

    @Column(name = "currency", length = 8)
    var currency: String? = null,

    @Column(name = "channel", length = 32)
    var channel: String? = null,

    // ---- manual review ----
    /** Action originally taken by the engine, set on the first manual review. */
    @Enumerated(EnumType.STRING)
    @Column(name = "original_action", length = 16)
    var originalAction: DecisionAction? = null,

    @Column(name = "review_status", length = 32, columnDefinition = "varchar(32) default 'AUTO'")
    var reviewStatus: String? = ReviewStatus.AUTO,

    @Column(name = "reviewed_by", length = 64)
    var reviewedBy: String? = null,

    @Column(name = "reviewed_at")
    var reviewedAt: Instant? = null,

    @Column(name = "review_note", length = 512)
    var reviewNote: String? = null,

    /** Optimistic locking counter preventing two ops analysts from concurrently reviewing the same payment. */
    @Version
    @Column(name = "version", nullable = false)
    var version: Long = 0L,
) {
    /** Review status with the default applied for rows created before the column existed. */
    val effectiveReviewStatus: String get() = reviewStatus ?: ReviewStatus.AUTO

    fun reasonCodeList(): List<String> = reasonCodes?.split(",")?.filter { it.isNotBlank() } ?: emptyList()

    companion object {
        fun from(decision: RiskDecision, payment: Payment? = null): DecisionAuditEntity = DecisionAuditEntity(
            decisionId = decision.decisionId,
            paymentId = decision.paymentId,
            endToEndId = decision.endToEndId,
            action = decision.action,
            riskScore = decision.riskScore,
            reasonCodes = decision.reasonCodes.joinToString(",") { it.name },
            latencyMs = decision.latencyMs,
            decidedAt = decision.decidedAt,
            debtorCustomerId = payment?.debtorCustomerId,
            creditorName = payment?.creditorName,
            creditorIban = payment?.creditorIban,
            amount = payment?.amount,
            currency = payment?.currency,
            channel = payment?.channel,
            reviewStatus = ReviewStatus.AUTO,
        )
    }
}
