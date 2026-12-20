package com.fintech.fraud

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.demo.DemoScenarioId
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.outbox.OutboxEventEntity
import com.fintech.fraud.outbox.OutboxEventRepository
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.outbox.OutboxStatus
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.DecisionService
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.kafka.PaymentEventProducer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.transaction.annotation.Transactional
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** DecisionService writes the audit row and the outbox row (no direct Kafka publish). */
class DecisionOutboxTest {

    private val props = FraudEngineProperties()
    private val seed = SeedData()
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val saved = mutableListOf<OutboxEventEntity>()

    private fun outboxRepo(failSave: Boolean = false): OutboxEventRepository = Proxy.newProxyInstance(
        OutboxEventRepository::class.java.classLoader,
        arrayOf(OutboxEventRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "save" -> if (failSave) throw RuntimeException("db write failed") else (args[0] as OutboxEventEntity).also { saved.add(it) }
            "countByStatus" -> saved.count { it.status == args[0] }.toLong()
            else -> null
        }
    } as OutboxEventRepository

    private val enrichmentProducer = mock(PaymentEventProducer::class.java)
    private val enrichment = EnrichmentService(enrichmentProducer, mock(StringRedisTemplate::class.java), props, seed)
    private val generator = SyntheticDataGenerator(seed)

    private fun engine(): RuleEngine = mock(RuleEngine::class.java).also { e ->
        val enriched = enrichment.enrich(generator.paymentFor(DemoScenarioId.MULE_PATTERN_HOLD))
        org.mockito.Mockito.`when`(e.evaluate(org.mockito.ArgumentMatchers.any() ?: enriched)).thenReturn(
            com.fintech.fraud.domain.RuleEvaluationResult(emptyList(), 65, emptyList(), false),
        )
    }

    @Test
    fun `decide saves the audit row and enqueues the decision in the outbox`() {
        val audit = mock(DecisionAuditRepository::class.java)
        val service = DecisionService(engine(), audit, OutboxService(outboxRepo(), mapper, props, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)), props)
        val enriched = enrichment.enrich(generator.paymentFor(DemoScenarioId.MULE_PATTERN_HOLD))

        val decision = service.decide(enriched)

        assertEquals(DecisionAction.HOLD, decision.action)
        val auditSaves = mockingDetails(audit).invocations.filter { it.method.name == "save" }
        assertEquals(1, auditSaves.size)
        assertEquals(decision.paymentId, (auditSaves[0].arguments[0] as DecisionAuditEntity).paymentId)

        assertEquals(1, saved.size)
        val row = saved[0]
        assertEquals(OutboxStatus.PENDING, row.status)
        assertEquals("decisions", row.topic)
        assertEquals("PAYMENT_DECISION", row.aggregateType)
        assertEquals(decision.paymentId.toString(), row.aggregateId)
        assertEquals(enriched.payment.debtorCustomerId, row.messageKey)
        assertEquals(Instant.EPOCH, row.nextAttemptAt)
        val payload = mapper.readValue(row.payload, RiskDecision::class.java)
        assertEquals(decision.decisionId, payload.decisionId)
        assertEquals(DecisionAction.HOLD, payload.action)

        // No direct (fire-and-forget) publish of the decision to Kafka from DecisionService.
        assertTrue(mockingDetails(enrichmentProducer).invocations.none { it.method.name.startsWith("publishDecision") })
    }

    @Test
    fun `outbox failure propagates so the surrounding transaction rolls back the audit row`() {
        val audit = mock(DecisionAuditRepository::class.java)
        val service = DecisionService(engine(), audit, OutboxService(outboxRepo(failSave = true), mapper, props), props)
        val enriched = enrichment.enrich(generator.paymentFor(DemoScenarioId.MULE_PATTERN_HOLD))

        assertThrows(RuntimeException::class.java) { service.decide(enriched) }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `decide is transactional so audit and outbox commit atomically`() {
        val tx = DecisionService::class.java.getMethod("decide", com.fintech.fraud.domain.EnrichedPayment::class.java)
            .getAnnotation(Transactional::class.java)
        assertTrue(tx != null, "DecisionService.decide must be @Transactional")
    }
}
