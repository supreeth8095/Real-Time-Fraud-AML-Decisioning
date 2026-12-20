package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.persistence.ReviewStatus
import com.fintech.fraud.service.ManualReviewService
import com.fintech.fraud.service.TransactionView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Dashboard + manual review tests using an in-memory fake repository and a mocked transactional outbox. */
class AdminDashboardTest {

    /** Minimal in-memory stand-in for the JPA repository. */
    private class FakeRepo : DecisionAuditRepository {
        val rows = mutableListOf<DecisionAuditEntity>()

        override fun findByPaymentId(paymentId: UUID) = rows.filter { it.paymentId == paymentId }
        override fun existsByPaymentId(paymentId: UUID) = rows.any { it.paymentId == paymentId }
        override fun findTop200ByOrderByDecidedAtDesc() = rows.sortedByDescending { it.decidedAt }.take(200)
        override fun findAllByOrderByDecidedAtDesc(pageable: Pageable) =
            rows.sortedByDescending { it.decidedAt }.drop(pageable.offset.toInt()).take(pageable.pageSize)
        override fun countByAction(action: DecisionAction) = rows.count { it.action == action }.toLong()
        override fun countByReviewStatus(reviewStatus: String) = rows.count { it.effectiveReviewStatus == reviewStatus }.toLong()
        override fun averageRiskScore(): Double? = if (rows.isEmpty()) null else rows.map { it.riskScore }.average()
        override fun averageLatencyMs(): Double? {
            val l = rows.mapNotNull { it.latencyMs }
            return if (l.isEmpty()) null else l.average()
        }
        override fun count(): Long = rows.size.toLong()
        override fun <S : DecisionAuditEntity> save(entity: S): S {
            if (rows.none { it === entity }) rows.add(entity)
            return entity
        }

        // Unused JpaRepository methods
        override fun flush() {}
        override fun <S : DecisionAuditEntity> saveAndFlush(entity: S): S = save(entity)
        override fun <S : DecisionAuditEntity> saveAllAndFlush(entities: MutableIterable<S>): MutableList<S> = saveAll(entities).toMutableList()
        override fun deleteAllInBatch(entities: MutableIterable<DecisionAuditEntity>) {}
        override fun deleteAllByIdInBatch(ids: MutableIterable<Long>) {}
        override fun deleteAllInBatch() {}
        override fun getOne(id: Long): DecisionAuditEntity = getReferenceById(id)
        override fun getById(id: Long): DecisionAuditEntity = getReferenceById(id)
        override fun getReferenceById(id: Long): DecisionAuditEntity = rows.first { it.id == id }
        override fun <S : DecisionAuditEntity> findAll(example: org.springframework.data.domain.Example<S>): MutableList<S> = mutableListOf()
        override fun <S : DecisionAuditEntity> findAll(example: org.springframework.data.domain.Example<S>, sort: org.springframework.data.domain.Sort): MutableList<S> = mutableListOf()
        override fun <S : DecisionAuditEntity> findAll(example: org.springframework.data.domain.Example<S>, pageable: Pageable): org.springframework.data.domain.Page<S> = org.springframework.data.domain.Page.empty()
        override fun <S : DecisionAuditEntity> saveAll(entities: MutableIterable<S>): MutableList<S> = entities.onEach { save(it) }.toMutableList()
        override fun findAll(): MutableList<DecisionAuditEntity> = rows.toMutableList()
        override fun findAll(sort: org.springframework.data.domain.Sort): MutableList<DecisionAuditEntity> = rows.toMutableList()
        override fun findAll(pageable: Pageable): org.springframework.data.domain.Page<DecisionAuditEntity> = org.springframework.data.domain.Page.empty()
        override fun findAllById(ids: MutableIterable<Long>): MutableList<DecisionAuditEntity> = rows.filter { it.id in ids }.toMutableList()
        override fun findById(id: Long): java.util.Optional<DecisionAuditEntity> = java.util.Optional.ofNullable(rows.firstOrNull { it.id == id })
        override fun existsById(id: Long) = rows.any { it.id == id }
        override fun deleteById(id: Long) { rows.removeIf { it.id == id } }
        override fun delete(entity: DecisionAuditEntity) { rows.remove(entity) }
        override fun deleteAllById(ids: MutableIterable<Long>) { rows.removeIf { it.id in ids } }
        override fun deleteAll(entities: MutableIterable<DecisionAuditEntity>) { rows.removeAll(entities.toSet()) }
        override fun deleteAll() = rows.clear()
        override fun <S : DecisionAuditEntity> findOne(example: org.springframework.data.domain.Example<S>): java.util.Optional<S> = java.util.Optional.empty()
        override fun <S : DecisionAuditEntity> count(example: org.springframework.data.domain.Example<S>) = 0L
        override fun <S : DecisionAuditEntity> exists(example: org.springframework.data.domain.Example<S>) = false
        override fun <S : DecisionAuditEntity, R : Any> findBy(
            example: org.springframework.data.domain.Example<S>,
            queryFunction: java.util.function.Function<org.springframework.data.repository.query.FluentQuery.FetchableFluentQuery<S>, R>,
        ): R = throw UnsupportedOperationException()
    }

    private lateinit var repo: FakeRepo
    private lateinit var outbox: OutboxService
    private lateinit var service: ManualReviewService
    private lateinit var mvc: MockMvc

    private val base = Instant.parse("2026-12-17T10:00:00Z")

    private fun row(
        action: DecisionAction,
        customer: String,
        payee: String,
        iban: String,
        score: Int,
        offsetSec: Long,
    ): DecisionAuditEntity = DecisionAuditEntity(
        paymentId = UUID.randomUUID(),
        endToEndId = "E2E-" + offsetSec,
        action = action,
        riskScore = score,
        reasonCodes = if (action == DecisionAction.APPROVE) "" else "NEW_PAYEE",
        latencyMs = 100 + offsetSec,
        decidedAt = base.plusSeconds(offsetSec),
        debtorCustomerId = customer,
        creditorName = payee,
        creditorIban = iban,
        amount = BigDecimal("100.00"),
        currency = "EUR",
    ).also { repo.rows.add(it) }

    private lateinit var approveRow: DecisionAuditEntity
    private lateinit var stepUpRow: DecisionAuditEntity
    private lateinit var holdRow: DecisionAuditEntity
    private lateinit var rejectRow: DecisionAuditEntity

    @BeforeEach
    fun setUp() {
        repo = FakeRepo()
        outbox = mock(OutboxService::class.java)
        service = ManualReviewService(repo, outbox)
        mvc = MockMvcBuilders.standaloneSetup(AdminDashboardController(service)).build()

        approveRow = row(DecisionAction.APPROVE, "CUST-1001", "Woningbouw Rent BV", "NL02ABNA0123456789", 0, 1)
        stepUpRow = row(DecisionAction.STEP_UP, "CUST-1001", "Secure Account Services", "DE89370400440532013000", 50, 2)
        holdRow = row(DecisionAction.HOLD, "CUST-1002", "Fast Logistics UAB", "LT121000011101001000", 65, 3)
        rejectRow = row(DecisionAction.REJECT, "CUST-1001", "Viktor Petrov Exports", "DE02120300000000202051", 100, 4)
    }

    /** Decisions enqueued in the transactional outbox (published to decisions later by OutboxRelay). */
    private fun publishedDecisions(): List<RiskDecision> =
        mockingDetails(outbox).invocations
            .filter { it.method.name == "enqueueDecision" }
            .map { it.arguments[0] as RiskDecision }

    @Test
    fun `approving a STEP_UP transaction updates the audit row and publishes APPROVE`() {
        val view = service.approve(stepUpRow.paymentId, "analyst-1", "Customer confirmed by phone")

        assertEquals("APPROVE", view.action)
        assertEquals("STEP_UP", view.originalAction)
        assertEquals(ReviewStatus.MANUALLY_APPROVED, view.reviewStatus)
        assertEquals(DecisionAction.APPROVE, stepUpRow.action)
        assertEquals(DecisionAction.STEP_UP, stepUpRow.originalAction)
        assertEquals("analyst-1", stepUpRow.reviewedBy)
        assertEquals("Customer confirmed by phone", stepUpRow.reviewNote)
        assertNotNull(stepUpRow.reviewedAt)

        val published = publishedDecisions()
        assertEquals(1, published.size)
        assertEquals(DecisionAction.APPROVE, published[0].action)
        assertEquals(stepUpRow.paymentId, published[0].paymentId)
    }

    @Test
    fun `approving a HOLD transaction updates the audit row and publishes APPROVE`() {
        mvc.perform(
            post("/api/admin/transactions/${holdRow.paymentId}/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"reviewer":"ops-analyst","note":"Mule check cleared"}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.action").value("APPROVE"))
            .andExpect(jsonPath("$.originalAction").value("HOLD"))
            .andExpect(jsonPath("$.reviewStatus").value("MANUALLY_APPROVED"))

        assertEquals(DecisionAction.APPROVE, holdRow.action)
        assertEquals(listOf(DecisionAction.APPROVE), publishedDecisions().map { it.action })
    }

    @Test
    fun `approve without a body uses the default reviewer`() {
        mvc.perform(post("/api/admin/transactions/${stepUpRow.paymentId}/approve"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.reviewedBy").value("ops-analyst"))
    }

    @Test
    fun `rejecting a HOLD transaction sets REJECT and publishes REJECT`() {
        val view = service.reject(holdRow.paymentId, null, null)
        assertEquals("REJECT", view.action)
        assertEquals(ReviewStatus.MANUALLY_REJECTED, view.reviewStatus)
        assertEquals(listOf(DecisionAction.REJECT), publishedDecisions().map { it.action })
    }

    @Test
    fun `approving a REJECT transaction returns 409 and publishes nothing`() {
        mvc.perform(post("/api/admin/transactions/${rejectRow.paymentId}/approve"))
            .andExpect(status().isConflict)
        assertEquals(DecisionAction.REJECT, rejectRow.action)
        assertTrue(publishedDecisions().isEmpty())
    }

    @Test
    fun `approving an already approved transaction returns 409`() {
        mvc.perform(post("/api/admin/transactions/${approveRow.paymentId}/approve"))
            .andExpect(status().isConflict)
        service.approve(stepUpRow.paymentId, null, null)
        // second approval of the same (now APPROVE) transaction conflicts
        mvc.perform(post("/api/admin/transactions/${stepUpRow.paymentId}/approve"))
            .andExpect(status().isConflict)
    }

    @Test
    fun `unknown payment returns 404`() {
        val ex = assertThrows(ResponseStatusException::class.java) { service.approve(UUID.randomUUID(), null, null) }
        assertEquals(HttpStatus.NOT_FOUND, ex.statusCode)
        mvc.perform(post("/api/admin/transactions/${UUID.randomUUID()}/reject"))
            .andExpect(status().isNotFound)
    }

    @Test
    fun `summary reports counts by effective action and averages`() {
        service.approve(stepUpRow.paymentId, null, null)
        val s = service.summary()
        assertEquals(4, s.total)
        assertEquals(2, s.approved) // original APPROVE + manually approved STEP_UP
        assertEquals(0, s.stepUp)
        assertEquals(1, s.hold)
        assertEquals(1, s.rejected)
        assertEquals(1, s.manuallyApproved)
        assertEquals(1, s.pendingReview)
        assertEquals(53.8, s.avgRiskScore) // (0 + 50 + 65 + 100) / 4 = 53.75 -> 53.8
        assertEquals(103, s.avgLatencyMs) // (101 + 102 + 103 + 104) / 4 = 102.5 -> 103

        mvc.perform(get("/api/admin/summary"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(4))
            .andExpect(jsonPath("$.pendingReview").value(1))
    }

    @Test
    fun `transactions are newest first and support filters, search and limit`() {
        fun ids(filter: String?, query: String? = null, limit: Int? = null): List<UUID> =
            service.transactions(filter, query, limit).map { it.paymentId }

        assertEquals(
            listOf(rejectRow, holdRow, stepUpRow, approveRow).map { it.paymentId },
            ids("ALL"),
        )
        assertEquals(setOf(stepUpRow.paymentId, holdRow.paymentId), ids("NEEDS_REVIEW").toSet())
        assertEquals(listOf(holdRow.paymentId), ids("HOLD"))
        assertEquals(listOf(rejectRow.paymentId), ids("reject"))
        assertEquals(listOf(holdRow.paymentId), ids(null, "logistics")) // case-insensitive payee name
        assertEquals(listOf(stepUpRow.paymentId), ids(null, "de89 3704".replace(" ", "")))
        assertEquals(listOf(holdRow.paymentId, stepUpRow.paymentId), ids(null, "cust-100").filter { it != approveRow.paymentId && it != rejectRow.paymentId })
        assertEquals(2, ids("ALL", null, 2).size)

        service.approve(holdRow.paymentId, null, null)
        assertEquals(listOf(holdRow.paymentId), ids("MANUALLY_APPROVED"))

        val ex = assertThrows(ResponseStatusException::class.java) { service.transactions("BOGUS", null, null) }
        assertEquals(HttpStatus.BAD_REQUEST, ex.statusCode)

        mvc.perform(get("/api/admin/transactions").param("filter", "NEEDS_REVIEW"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].reviewable").value(true))
    }

    @Test
    fun `legacy rows without review status are treated as AUTO`() {
        val legacy = row(DecisionAction.STEP_UP, "C1", "P", "X", 40, 5).apply { reviewStatus = null }
        val view: TransactionView = service.transactions("ALL", null, null).first { it.paymentId == legacy.paymentId }
        assertEquals(ReviewStatus.AUTO, view.reviewStatus)
    }

    /** Adds a second audit row for [paymentId], as happens when a restart re-ingests the same transaction. */
    private fun duplicateRow(paymentId: java.util.UUID, action: DecisionAction, offsetSec: Long): DecisionAuditEntity =
        row(action, "CUST-1001", "Dup Payee", "NL00DUP0000000000", 55, offsetSec).also { it.paymentId = paymentId }

    @Test
    fun `stale duplicate STEP_UP or HOLD rows are hidden when a newer decision for the same paymentId exists`() {
        // Older STEP_UP copy stays STEP_UP while the newer re-ingested copy was approved by an analyst.
        val newerApproved = duplicateRow(stepUpRow.paymentId, DecisionAction.APPROVE, 10)
        val newerRejected = duplicateRow(holdRow.paymentId, DecisionAction.REJECT, 11)

        val needsReview = service.transactions("NEEDS_REVIEW", null, null)
        assertTrue(needsReview.none { it.paymentId == stepUpRow.paymentId }, "stale STEP_UP duplicate must not be listed")
        assertTrue(needsReview.none { it.paymentId == holdRow.paymentId }, "stale HOLD duplicate must not be listed")

        val all = service.transactions("ALL", null, null)
        assertEquals(4, all.size)
        assertEquals(newerApproved.decisionId, all.single { it.paymentId == stepUpRow.paymentId }.decisionId)
        assertEquals("APPROVE", all.single { it.paymentId == stepUpRow.paymentId }.action)
        assertEquals(newerRejected.decisionId, all.single { it.paymentId == holdRow.paymentId }.decisionId)
        assertEquals("REJECT", all.single { it.paymentId == holdRow.paymentId }.action)
        // newest first ordering is preserved
        assertEquals(all.map { it.decidedAt }.sortedDescending(), all.map { it.decidedAt })

        mvc.perform(get("/api/admin/transactions").param("filter", "NEEDS_REVIEW"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(0))
    }

    @Test
    fun `duplicate rows still pending review are listed once and can be reviewed`() {
        val newerStepUp = duplicateRow(stepUpRow.paymentId, DecisionAction.STEP_UP, 10)
        val needsReview = service.transactions("NEEDS_REVIEW", null, null)
        assertEquals(1, needsReview.count { it.paymentId == stepUpRow.paymentId })
        assertEquals(newerStepUp.decisionId, needsReview.single { it.paymentId == stepUpRow.paymentId }.decisionId)

        val view = service.approve(stepUpRow.paymentId, "analyst-1", null)
        assertEquals(newerStepUp.decisionId, view.decisionId)
        assertEquals(DecisionAction.APPROVE, newerStepUp.action)
    }

    @Test
    fun `summary pendingReview ignores stale duplicate rows whose paymentId has a newer final decision`() {
        duplicateRow(stepUpRow.paymentId, DecisionAction.APPROVE, 10) // stale STEP_UP + newer APPROVE
        duplicateRow(holdRow.paymentId, DecisionAction.REJECT, 11)   // stale HOLD + newer REJECT

        val s = service.summary()
        assertEquals(0, s.pendingReview)
        assertEquals(4, s.total) // 4 distinct payments, 6 rows
        assertEquals(2, s.approved)
        assertEquals(0, s.stepUp)
        assertEquals(0, s.hold)
        assertEquals(2, s.rejected)
        assertEquals(service.transactions("NEEDS_REVIEW", null, null).size.toLong(), s.pendingReview)

        mvc.perform(get("/api/admin/summary"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.pendingReview").value(0))
            .andExpect(jsonPath("$.total").value(4))
    }
}
