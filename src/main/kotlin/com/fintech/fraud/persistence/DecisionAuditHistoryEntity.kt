package com.fintech.fraud.persistence

import com.fintech.fraud.domain.DecisionAction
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
import java.time.Instant
import java.util.UUID

/**
 * Append-only regulatory audit history for every state transition of a payment decision.
 * Rows are never updated or deleted: each initial engine decision and each manual review
 * appends a new immutable entry.
 */
@Entity
@Table(
    name = "decision_audit_history",
    indexes = [Index(name = "idx_decision_audit_history_payment_id", columnList = "payment_id")],
)
class DecisionAuditHistoryEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "payment_id", nullable = false)
    var paymentId: UUID = UUID.randomUUID(),

    @Column(name = "decision_id", nullable = false)
    var decisionId: UUID = UUID.randomUUID(),

    /** Previous action before this transition (null for the initial automatic engine decision). */
    @Enumerated(EnumType.STRING)
    @Column(name = "from_action", length = 16)
    var fromAction: DecisionAction? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "to_action", nullable = false, length = 16)
    var toAction: DecisionAction = DecisionAction.APPROVE,

    @Column(name = "review_status", nullable = false, length = 32)
    var reviewStatus: String = ReviewStatus.AUTO,

    /** "SYSTEM" for automated engine decisions, or the authenticated ops analyst username. */
    @Column(name = "actor", nullable = false, length = 64)
    var actor: String = SYSTEM_ACTOR,

    @Column(name = "note", length = 512)
    var note: String? = null,

    @Column(name = "risk_score", nullable = false)
    var riskScore: Int = 0,

    @Column(name = "recorded_at", nullable = false)
    var recordedAt: Instant = Instant.now(),
) {
    companion object {
        const val SYSTEM_ACTOR = "SYSTEM"

        fun autoDecision(decision: RiskDecision): DecisionAuditHistoryEntity = DecisionAuditHistoryEntity(
            paymentId = decision.paymentId,
            decisionId = decision.decisionId,
            fromAction = null,
            toAction = decision.action,
            reviewStatus = ReviewStatus.AUTO,
            actor = SYSTEM_ACTOR,
            note = if (decision.reasonCodes.isEmpty()) null else decision.reasonCodes.joinToString(",") { it.name },
            riskScore = decision.riskScore,
            recordedAt = decision.decidedAt,
        )

        fun manualReview(
            saved: DecisionAuditEntity,
            fromAction: DecisionAction,
            toAction: DecisionAction,
            reviewStatus: String,
        ): DecisionAuditHistoryEntity = DecisionAuditHistoryEntity(
            paymentId = saved.paymentId,
            decisionId = saved.decisionId,
            fromAction = fromAction,
            toAction = toAction,
            reviewStatus = reviewStatus,
            actor = saved.reviewedBy ?: "ops-analyst",
            note = saved.reviewNote,
            riskScore = saved.riskScore,
            recordedAt = saved.reviewedAt ?: Instant.now(),
        )
    }
}
