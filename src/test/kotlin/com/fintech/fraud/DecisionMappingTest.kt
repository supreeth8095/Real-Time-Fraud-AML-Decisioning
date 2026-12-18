package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.service.DecisionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

/** Pure unit test of score-band mapping; no Spring context or infrastructure needed. */
class DecisionMappingTest {

    private val service = DecisionService(
        ruleEngine = mock(RuleEngine::class.java),
        auditRepository = mock(DecisionAuditRepository::class.java),
        producer = mock(PaymentEventProducer::class.java),
        props = FraudEngineProperties(),
    )

    private fun eval(score: Int, hardStop: Boolean = false) =
        RuleEvaluationResult(hits = emptyList(), riskScore = score, reasonCodes = emptyList(), hardStop = hardStop)

    @Test
    fun `maps score bands to actions`() {
        assertEquals(DecisionAction.APPROVE, service.mapToAction(eval(0)))
        assertEquals(DecisionAction.STEP_UP, service.mapToAction(eval(30)))
        assertEquals(DecisionAction.HOLD, service.mapToAction(eval(60)))
        assertEquals(DecisionAction.REJECT, service.mapToAction(eval(85)))
    }

    @Test
    fun `hard stop forces reject`() {
        assertEquals(DecisionAction.REJECT, service.mapToAction(eval(0, hardStop = true)))
    }
}
