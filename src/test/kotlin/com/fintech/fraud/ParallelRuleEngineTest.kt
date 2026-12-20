package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Customer
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import com.fintech.fraud.domain.VelocitySnapshot
import com.fintech.fraud.rules.FraudRule
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.rules.RuleResult
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicBoolean

class ParallelRuleEngineTest {

    private fun samplePayment() = EnrichedPayment(
        payment = Payment(
            endToEndId = "E2E-VT-1",
            debtorCustomerId = "CUST-1",
            debtorIban = "NL91ABNA0417164300",
            creditorName = "Payee",
            creditorIban = "NL02ABNA0123456789",
            amount = BigDecimal("100.00"),
        ),
        customer = Customer(customerId = "CUST-1", fullName = "Anna"),
        isNewPayee = false,
        velocity = VelocitySnapshot(300, 1, BigDecimal("100.00")),
    )

    @Test
    fun `executes rules in parallel on Java 21 virtual threads and records per-rule Micrometer timers`() {
        val ranOnVirtualThread = AtomicBoolean(false)
        fun slowRule(ruleName: String, score: Int, delayMs: Long) = object : FraudRule {
            override val name = ruleName
            override val category = RuleCategory.AMOUNT
            override fun evaluate(payment: EnrichedPayment): RuleResult {
                if (Thread.currentThread().isVirtual) ranOnVirtualThread.set(true)
                Thread.sleep(delayMs)
                return RuleHit(name, category, triggered = true, scoreContribution = score, reasonCode = ReasonCode.AMOUNT_ANOMALY)
            }
        }

        val registry = SimpleMeterRegistry()
        val props = FraudEngineProperties(rules = FraudEngineProperties.Rules(perRuleTimeoutMs = 500))
        val engine = RuleEngine(
            listOf(slowRule("r1", 10, 60), slowRule("r2", 15, 60), slowRule("r3", 20, 60)),
            props,
            registry,
        )

        val startMs = System.currentTimeMillis()
        val result = engine.evaluate(samplePayment())
        val elapsedMs = System.currentTimeMillis() - startMs
        engine.shutdown()

        assertTrue(ranOnVirtualThread.get(), "Expected rules to execute on Java 21 virtual threads")
        assertEquals(45, result.riskScore)
        assertTrue(elapsedMs < 170, "Expected parallel execution (<170ms for 3x60ms rules), took ${elapsedMs}ms")

        for (name in listOf("r1", "r2", "r3")) {
            val timer = registry.find(RuleEngine.RULE_LATENCY_METRIC).tag("rule", name).timer()
            assertTrue(timer != null && timer.count() == 1L, "Expected Micrometer timer for rule $name")
        }
    }

    @Test
    fun `slow rule exceeding per-rule timeout returns RULE_EVALUATION_ERROR without delaying fast rules`() {
        val fastRule = object : FraudRule {
            override val name = "fast-rule"
            override val category = RuleCategory.PAYEE
            override fun evaluate(payment: EnrichedPayment): RuleResult =
                RuleHit(name, category, triggered = true, scoreContribution = 20, reasonCode = ReasonCode.NEW_PAYEE)
        }
        val hungRule = object : FraudRule {
            override val name = "hung-rule"
            override val category = RuleCategory.SANCTIONS
            override fun evaluate(payment: EnrichedPayment): RuleResult {
                Thread.sleep(2_000)
                return RuleHit(name, category, triggered = false, scoreContribution = 0)
            }
        }

        val props = FraudEngineProperties(rules = FraudEngineProperties.Rules(perRuleTimeoutMs = 80))
        val engine = RuleEngine(listOf(fastRule, hungRule), props)

        val startMs = System.currentTimeMillis()
        val result = engine.evaluate(samplePayment())
        val elapsedMs = System.currentTimeMillis() - startMs
        engine.shutdown()

        assertTrue(elapsedMs < 500, "Expected timeout well below 2000ms sleep, took ${elapsedMs}ms")
        assertEquals(20, result.riskScore)
        assertTrue(result.reasonCodes.contains(ReasonCode.NEW_PAYEE))
        assertTrue(result.reasonCodes.contains(ReasonCode.RULE_EVALUATION_ERROR))
        val hungHit = result.hits.first { it.ruleName == "hung-rule" }
        assertTrue(hungHit.triggered)
        assertEquals(0, hungHit.scoreContribution)
        assertEquals(ReasonCode.RULE_EVALUATION_ERROR, hungHit.reasonCode)
    }

    @Test
    fun `rule throwing exception degrades cleanly to RULE_EVALUATION_ERROR`() {
        val brokenRule = object : FraudRule {
            override val name = "broken-rule"
            override val category = RuleCategory.VELOCITY
            override fun evaluate(payment: EnrichedPayment): RuleResult = throw IllegalStateException("boom")
        }
        val engine = RuleEngine(listOf(brokenRule))
        val result = engine.evaluate(samplePayment())
        engine.shutdown()

        assertEquals(0, result.riskScore)
        assertEquals(listOf(ReasonCode.RULE_EVALUATION_ERROR), result.reasonCodes)
        assertEquals("boom", result.hits.single().details)
    }
}
