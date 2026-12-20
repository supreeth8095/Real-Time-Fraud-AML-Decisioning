package com.fintech.fraud.service

import com.fintech.fraud.metrics.LatencySnapshot
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.outbox.OutboxEventRepository
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.outbox.OutboxStatus
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryRepository
import com.fintech.fraud.persistence.DecisionAuditRepository
import jakarta.persistence.OptimisticLockException
import org.springframework.orm.ObjectOptimisticLockingFailureException
import com.fintech.fraud.persistence.ReviewStatus
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.math.roundToLong

data class DashboardSummary(
    val total: Long,
    val approved: Long,
    val stepUp: Long,
    val hold: Long,
    val rejected: Long,
    val manuallyApproved: Long,
    val manuallyRejected: Long,
    val pendingReview: Long,
    val avgRiskScore: Double,
    val avgLatencyMs: Long,
    /** Rolling end-to-end p50/p95/p99 from Micrometer (filled in by AdminDashboardController). */
    val latency: LatencySnapshot = LatencySnapshot.EMPTY,
    /** Decision events waiting in the transactional outbox to be published to decisions. */
    val outboxPending: Long = 0L,
    /** Outbox events that exhausted all relay retries (kept for inspection / requeue). */
    val outboxFailed: Long = 0L,
)

data class TransactionView(
    val paymentId: UUID,
    val decisionId: UUID,
    val endToEndId: String?,
    val decidedAt: Instant,
    val customerId: String?,
    val payeeName: String?,
    val payeeAccount: String?,
    val amount: BigDecimal?,
    val currency: String?,
    val channel: String?,
    val action: String,
    val originalAction: String?,
    val riskScore: Int,
    val reasonCodes: List<String>,
    val latencyMs: Long?,
    val reviewStatus: String,
    val reviewedBy: String?,
    val reviewedAt: Instant?,
    val reviewNote: String?,
    val reviewable: Boolean,
) {
    companion object {
        fun from(e: DecisionAuditEntity) = TransactionView(
            paymentId = e.paymentId,
            decisionId = e.decisionId,
            endToEndId = e.endToEndId,
            decidedAt = e.decidedAt,
            customerId = e.debtorCustomerId,
            payeeName = e.creditorName,
            payeeAccount = e.creditorIban,
            amount = e.amount,
            currency = e.currency,
            channel = e.channel,
            action = e.action.name,
            originalAction = e.originalAction?.name,
            riskScore = e.riskScore,
            reasonCodes = e.reasonCodeList(),
            latencyMs = e.latencyMs,
            reviewStatus = e.effectiveReviewStatus,
            reviewedBy = e.reviewedBy,
            reviewedAt = e.reviewedAt,
            reviewNote = e.reviewNote,
            reviewable = e.action == DecisionAction.STEP_UP || e.action == DecisionAction.HOLD,
        )
    }
}

data class AuditHistoryView(
    val id: Long?,
    val paymentId: UUID,
    val decisionId: UUID,
    val fromAction: String?,
    val toAction: String,
    val reviewStatus: String,
    val actor: String,
    val note: String?,
    val riskScore: Int,
    val recordedAt: Instant,
) {
    companion object {
        fun from(e: DecisionAuditHistoryEntity) = AuditHistoryView(
            id = e.id,
            paymentId = e.paymentId,
            decisionId = e.decisionId,
            fromAction = e.fromAction?.name,
            toAction = e.toAction.name,
            reviewStatus = e.reviewStatus,
            actor = e.actor,
            note = e.note,
            riskScore = e.riskScore,
            recordedAt = e.recordedAt,
        )
    }
}

/** Read models and manual review actions for the ops dashboard. */
@Service
class ManualReviewService(
    private val auditRepository: DecisionAuditRepository,
    private val outboxService: OutboxService,
    /** Optional so unit tests can build the service without the outbox table. */
    private val outboxRepository: OutboxEventRepository? = null,
    /** Optional so existing unit tests can build the service without the history table. */
    private val historyRepository: DecisionAuditHistoryRepository? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun summary(): DashboardSummary {
        // Count each payment once, using its latest decision, so the KPIs (especially pendingReview)
        // match the deduplicated transaction lists and the Needs Action tab.
        val latest = latestPerPayment(auditRepository.findAll())
        fun byAction(a: DecisionAction) = latest.count { it.action == a }.toLong()
        fun byStatus(st: String) = latest.count { it.effectiveReviewStatus == st }.toLong()
        val stepUp = byAction(DecisionAction.STEP_UP)
        val hold = byAction(DecisionAction.HOLD)
        val latencies = latest.mapNotNull { it.latencyMs }
        return DashboardSummary(
            total = latest.size.toLong(),
            approved = byAction(DecisionAction.APPROVE),
            stepUp = stepUp,
            hold = hold,
            rejected = byAction(DecisionAction.REJECT),
            manuallyApproved = byStatus(ReviewStatus.MANUALLY_APPROVED),
            manuallyRejected = byStatus(ReviewStatus.MANUALLY_REJECTED),
            pendingReview = stepUp + hold,
            avgRiskScore = (if (latest.isEmpty()) 0.0 else latest.map { it.riskScore }.average()).let { (it * 10).roundToLong() / 10.0 },
            avgLatencyMs = (if (latencies.isEmpty()) 0.0 else latencies.average()).roundToLong(),
            outboxPending = outboxCount(OutboxStatus.PENDING),
            outboxFailed = outboxCount(OutboxStatus.FAILED),
        )
    }

    private fun outboxCount(status: OutboxStatus): Long =
        try {
            outboxRepository?.countByStatus(status) ?: 0L
        } catch (ex: Exception) {
            log.debug("Outbox count unavailable: {}", ex.toString())
            0L
        }

    fun transactions(filter: String?, query: String?, limit: Int?): List<TransactionView> {
        val f = filter?.trim()?.uppercase()?.ifEmpty { null } ?: "ALL"
        val q = query?.trim()?.lowercase()?.ifEmpty { null }
        val max = (limit ?: 100).coerceIn(1, 200)
        // Load a window of recent rows, then filter in memory (fine for a demo-sized audit table).
        // Load a generous window so deduplication by paymentId does not shrink the result below max
        // just because the newest rows contain duplicates.
        val window = if (f == "ALL" && q == null) maxOf(max, 2000) else 2000
        // Newest first, so distinctBy keeps the latest decision per paymentId. This hides stale duplicate
        // rows (e.g. re-ingested Open Banking transactions after a restart) whose newer copy was already
        // approved/rejected, which otherwise caused 409 Conflict on Approve/Reject.
        return latestPerPayment(auditRepository.findAllByOrderByDecidedAtDesc(PageRequest.of(0, window)))
            .asSequence()
            .filter { matchesFilter(it, f) }
            .filter { q == null || matchesQuery(it, q) }
            .take(max)
            .map { TransactionView.from(it) }
            .toList()
    }

    /**
     * Keeps only the latest audit row per paymentId, newest first. Ties on decidedAt are broken by the
     * highest id (most recently inserted row) so lists and [review] always agree on the same row.
     */
    private fun latestPerPayment(rows: List<DecisionAuditEntity>): List<DecisionAuditEntity> =
        rows.sortedWith(compareByDescending<DecisionAuditEntity> { it.decidedAt }.thenByDescending { it.id ?: Long.MIN_VALUE })
            .distinctBy { it.paymentId }

    private fun matchesFilter(e: DecisionAuditEntity, f: String): Boolean = when (f) {
        "ALL" -> true
        "NEEDS_REVIEW" -> e.action == DecisionAction.STEP_UP || e.action == DecisionAction.HOLD
        "APPROVE", "STEP_UP", "HOLD", "REJECT" -> e.action.name == f
        "MANUALLY_APPROVED" -> e.effectiveReviewStatus == ReviewStatus.MANUALLY_APPROVED
        "MANUALLY_REJECTED" -> e.effectiveReviewStatus == ReviewStatus.MANUALLY_REJECTED
        else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown filter: $f")
    }

    private fun matchesQuery(e: DecisionAuditEntity, q: String): Boolean =
        listOfNotNull(e.debtorCustomerId, e.creditorName, e.creditorIban, e.paymentId.toString(), e.endToEndId)
            .any { it.lowercase().contains(q) }

    fun history(paymentId: UUID): List<AuditHistoryView> =
        historyRepository?.findByPaymentIdOrderByRecordedAtAscIdAsc(paymentId)?.map { AuditHistoryView.from(it) }
            ?: emptyList()

    @Transactional
    fun approve(paymentId: UUID, reviewer: String?, note: String?): TransactionView =
        review(paymentId, DecisionAction.APPROVE, ReviewStatus.MANUALLY_APPROVED, reviewer, note)

    @Transactional
    fun reject(paymentId: UUID, reviewer: String?, note: String?): TransactionView =
        review(paymentId, DecisionAction.REJECT, ReviewStatus.MANUALLY_REJECTED, reviewer, note)

    private fun review(
        paymentId: UUID,
        newAction: DecisionAction,
        newStatus: String,
        reviewer: String?,
        note: String?,
    ): TransactionView {
        val entity = latestPerPayment(auditRepository.findByPaymentId(paymentId)).firstOrNull()
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No decision found for payment $paymentId")

        if (entity.action != DecisionAction.STEP_UP && entity.action != DecisionAction.HOLD) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Payment $paymentId is ${entity.action}; only STEP_UP or HOLD transactions can be reviewed manually",
            )
        }

        val previousAction = entity.action
        if (entity.originalAction == null) entity.originalAction = previousAction
        entity.action = newAction
        entity.reviewStatus = newStatus
        entity.reviewedBy = reviewer?.trim()?.take(64)?.ifEmpty { null } ?: "ops-analyst"
        entity.reviewedAt = Instant.now()
        entity.reviewNote = note?.trim()?.take(512)?.ifEmpty { null }
        val saved = try {
            auditRepository.save(entity)
        } catch (ex: ObjectOptimisticLockingFailureException) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Payment $paymentId was already reviewed concurrently by another analyst",
                ex,
            )
        } catch (ex: OptimisticLockException) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Payment $paymentId was already reviewed concurrently by another analyst",
                ex,
            )
        }
        historyRepository?.save(DecisionAuditHistoryEntity.manualReview(saved, previousAction, newAction, newStatus))

        val decision = RiskDecision(
            decisionId = saved.decisionId,
            paymentId = saved.paymentId,
            endToEndId = saved.endToEndId ?: saved.paymentId.toString(),
            action = newAction,
            riskScore = saved.riskScore,
            reasonCodes = saved.reasonCodeList().mapNotNull { runCatching { ReasonCode.valueOf(it) }.getOrNull() },
            decidedAt = saved.reviewedAt ?: Instant.now(),
            latencyMs = saved.latencyMs,
        )
        // Transactional outbox: the audit update and the outbox row commit atomically; OutboxRelay publishes.
        outboxService.enqueueDecision(decision, saved.debtorCustomerId ?: saved.paymentId.toString())
        log.info("Manual review: payment {} {} -> {} by {}", paymentId, saved.originalAction, newAction, saved.reviewedBy)
        return TransactionView.from(saved)
    }
}
