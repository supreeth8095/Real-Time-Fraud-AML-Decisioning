package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.demo.DemoScenarioId
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.AmountAnomalyRule
import com.fintech.fraud.rules.MulePatternRule
import com.fintech.fraud.rules.NewPayeeRule
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.rules.SanctionsFuzzyMatchRule
import com.fintech.fraud.rules.VelocityRule
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.DecisionService
import com.fintech.fraud.service.EnrichmentService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock
import org.springframework.data.redis.core.StringRedisTemplate

/**
 * Runs each synthetic scenario through enrichment -> rule engine -> decision (no Kafka/Redis/DB),
 * and checks the four scenarios produce four distinct, expected decisions.
 */
class DemoScenarioPipelineTest {

    private val props = FraudEngineProperties()
    private val seed = SeedData()
    private val producer = mock(PaymentEventProducer::class.java)
    private val outbox = mock(OutboxService::class.java)
    private val redis = mock(StringRedisTemplate::class.java)
    private val audit = mock(DecisionAuditRepository::class.java)

    private val generator = SyntheticDataGenerator(seed)
    private val enrichment = EnrichmentService(producer, redis, props, seed)
    private val engine = RuleEngine(
        listOf(
            NewPayeeRule(),
            AmountAnomalyRule(props),
            VelocityRule(redis, props),
            MulePatternRule(),
            SanctionsFuzzyMatchRule(props, seed),
        ),
    )
    private val decisions = DecisionService(engine, audit, outbox, props)

    private fun run(id: DemoScenarioId): RiskDecision = decisions.decide(enrichment.enrich(generator.paymentFor(id)))

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "NORMAL_APPROVE, APPROVE",
        "NEW_PAYEE_STEP_UP, STEP_UP",
        "MULE_PATTERN_HOLD, HOLD",
        "SANCTIONS_REJECT, REJECT",
    )
    fun `scenario produces expected decision`(id: DemoScenarioId, expected: DecisionAction) {
        val decision = run(id)
        assertEquals(expected, decision.action, "score=${decision.riskScore}, reasons=${decision.reasonCodes}")
        assertEquals(expected, generator.preset(id).expectedDecision)
    }

    @Test
    fun `four scenarios produce four distinct decisions`() {
        val actions = DemoScenarioId.entries.map { run(it).action }
        assertEquals(4, actions.toSet().size, "actions=$actions")
    }

    @Test
    fun `scenarios carry the expected reason codes`() {
        assertTrue(run(DemoScenarioId.NORMAL_APPROVE).reasonCodes.isEmpty())
        assertTrue(run(DemoScenarioId.NEW_PAYEE_STEP_UP).reasonCodes.containsAll(listOf(ReasonCode.NEW_PAYEE, ReasonCode.AMOUNT_ANOMALY)))
        assertTrue(run(DemoScenarioId.MULE_PATTERN_HOLD).reasonCodes.contains(ReasonCode.MULE_ACCOUNT_PATTERN))
        assertTrue(run(DemoScenarioId.SANCTIONS_REJECT).reasonCodes.contains(ReasonCode.SANCTIONS_MATCH))
    }

    @Test
    fun `live Redis window snapshot drives the velocity rule for unseeded customers`() {
        val base = generator.paymentFor(DemoScenarioId.NORMAL_APPROVE).copy(debtorCustomerId = "PAYSIM-C123")
        val quiet = enrichment.enrich(base, com.fintech.fraud.domain.VelocitySnapshot(300, 1, java.math.BigDecimal("50.00")))
        assertEquals(1, quiet.velocity.paymentCount)
        val burst = enrichment.enrich(base, com.fintech.fraud.domain.VelocitySnapshot(300, 7, java.math.BigDecimal("700.00")))
        val hit = VelocityRule(redis, props).evaluate(burst)
        assertTrue(hit.triggered)
        assertEquals(ReasonCode.VELOCITY_COUNT_BREACH, hit.reasonCode)
    }

    @Test
    fun `seeded velocity acts as a floor under the live window`() {
        val base = generator.paymentFor(DemoScenarioId.NORMAL_APPROVE).copy(debtorCustomerId = "CUST-1002")
        val live = enrichment.enrich(base, com.fintech.fraud.domain.VelocitySnapshot(300, 1, java.math.BigDecimal("12000.00")))
        assertEquals(4, live.velocity.paymentCount) // seeded typical count wins
        assertEquals(0, java.math.BigDecimal("12000.00").compareTo(live.velocity.totalAmount)) // live amount wins
    }

    @Test
    fun `high velocity seeded customer triggers velocity rule`() {
        val base = generator.paymentFor(DemoScenarioId.NORMAL_APPROVE)
        val enriched = enrichment.enrich(base.copy(debtorCustomerId = "CUST-1002"))
        // Seeded typical velocity for CUST-1002 is 4 payments; simulate a burst above the limit.
        val burst = enriched.copy(velocity = enriched.velocity.copy(paymentCount = 9))
        val result = engine.evaluate(burst)
        assertTrue(result.reasonCodes.contains(ReasonCode.VELOCITY_COUNT_BREACH))
    }
}
