package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.demo.DemoScenarioId
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.domain.VelocitySnapshot
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.kafka.RawPaymentConsumer
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryRepository
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.DecisionService
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.service.ManualReviewService
import com.fintech.fraud.velocity.PayeeFanInTracker
import com.fintech.fraud.velocity.VelocityTracker
import jakarta.persistence.OptimisticLockException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.util.UUID

class IdempotencyAndOptimisticLockTest {

    private val props = FraudEngineProperties()
    private val seed = SeedData()
    private val generator = SyntheticDataGenerator(seed)

    @Test
    fun `DecisionService skips redelivered paymentId idempotently without re-scoring or enqueuing outbox`() {
        val payment = generator.paymentFor(DemoScenarioId.MULE_PATTERN_HOLD)
        val existingAudit = DecisionAuditEntity(
            id = 42L,
            decisionId = UUID.randomUUID(),
            paymentId = payment.paymentId,
            endToEndId = payment.endToEndId,
            action = DecisionAction.HOLD,
            riskScore = 65,
            reasonCodes = "MULE_ACCOUNT_PATTERN",
        )
        val ruleEngine = mock(RuleEngine::class.java)
        val auditRepo = mock(DecisionAuditRepository::class.java)
        val outboxService = mock(OutboxService::class.java)
        val historyRepo = mock(DecisionAuditHistoryRepository::class.java)
        `when`(auditRepo.findByPaymentId(payment.paymentId)).thenReturn(listOf(existingAudit))

        val enrichment = EnrichmentService(mock(PaymentEventProducer::class.java), mock(StringRedisTemplate::class.java), props, seed)
        val service = DecisionService(ruleEngine, auditRepo, outboxService, props, null, historyRepo)

        val result = service.decide(enrichment.enrich(payment))

        assertEquals(existingAudit.decisionId, result.decisionId)
        assertEquals(DecisionAction.HOLD, result.action)
        assertEquals(65, result.riskScore)
        verify(ruleEngine, never()).evaluate(org.mockito.ArgumentMatchers.any() ?: enrichment.enrich(payment))
        verify(auditRepo, never()).save(org.mockito.ArgumentMatchers.any() ?: existingAudit)
        verify(historyRepo, never()).save(org.mockito.ArgumentMatchers.any() ?: com.fintech.fraud.persistence.DecisionAuditHistoryEntity())
        verify(outboxService, never()).enqueueDecision(
            org.mockito.ArgumentMatchers.any() ?: result,
            org.mockito.ArgumentMatchers.anyString() ?: "",
        )
    }

    @Test
    fun `RawPaymentConsumer skips redelivered paymentId when decision already exists`() {
        val payment = generator.paymentFor(DemoScenarioId.NORMAL_APPROVE)
        val enrichment = mock(EnrichmentService::class.java)
        val velocity = mock(VelocityTracker::class.java)
        val fanIn = mock(PayeeFanInTracker::class.java)
        val auditRepo = mock(DecisionAuditRepository::class.java)
        `when`(auditRepo.existsByPaymentId(payment.paymentId)).thenReturn(true)

        val consumer = RawPaymentConsumer(enrichment, velocity, fanIn, auditRepo)
        consumer.onRawPayment(payment)

        verify(velocity, never()).recordAndSnapshot(payment)
        verify(fanIn, never()).recordAndCountDistinctSenders(payment)
        verify(enrichment, never()).enrichAndPublish(payment, VelocitySnapshot(300, 0, BigDecimal.ZERO), 0)
    }

    @Test
    fun `ManualReviewService translates optimistic locking failure to 409 Conflict`() {
        val paymentId = UUID.randomUUID()
        val row = DecisionAuditEntity(
            id = 1L,
            paymentId = paymentId,
            action = DecisionAction.HOLD,
            riskScore = 65,
            version = 0L,
        )
        val auditRepo = mock(DecisionAuditRepository::class.java)
        val outboxService = mock(OutboxService::class.java)
        `when`(auditRepo.findByPaymentId(paymentId)).thenReturn(listOf(row))
        `when`(auditRepo.save(row)).thenThrow(
            ObjectOptimisticLockingFailureException(DecisionAuditEntity::class.java, 1L),
        )

        val service = ManualReviewService(auditRepo, outboxService)
        val ex = assertThrows(ResponseStatusException::class.java) {
            service.approve(paymentId, "analyst-2", "Concurrent click")
        }
        assertEquals(HttpStatus.CONFLICT, ex.statusCode)
        assertEquals(true, ex.reason?.contains("concurrently"))
    }

    @Test
    fun `AdminDashboardController returns 409 Conflict when OptimisticLockException occurs on commit`() {
        val paymentId = UUID.randomUUID()
        val reviewService = mock(ManualReviewService::class.java)
        `when`(reviewService.approve(paymentId, null, null)).thenThrow(OptimisticLockException("stale version"))
        val mvc = MockMvcBuilders.standaloneSetup(AdminDashboardController(reviewService)).build()

        mvc.perform(post("/api/admin/transactions/$paymentId/approve"))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("Payment was already reviewed concurrently by another analyst"))
    }
}
