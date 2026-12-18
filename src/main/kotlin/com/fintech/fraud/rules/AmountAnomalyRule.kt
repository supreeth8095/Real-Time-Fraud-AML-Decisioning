package com.fintech.fraud.rules

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** Flags amounts that deviate strongly from the customer's historical baseline (z-score). */
@Component
class AmountAnomalyRule(private val props: FraudEngineProperties) : FraudRule {
    override val name: String = "amount-anomaly"
    override val category: RuleCategory = RuleCategory.AMOUNT

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        val customer = payment.customer
        val stdDev = customer.baselineStdDevAmount
        // TODO: use robust statistics (median / MAD) and per-rail baselines; handle cold-start customers.
        val zScore: Double = if (stdDev <= BigDecimal.ZERO) {
            0.0
        } else {
            (payment.payment.amount - customer.baselineAvgAmount).toDouble() / stdDev.toDouble()
        }
        val triggered = zScore > props.rules.amountZScoreThreshold
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = if (triggered) 30 else 0,
            reasonCode = if (triggered) ReasonCode.AMOUNT_ANOMALY else null,
            details = "zScore=%.2f, threshold=%.2f".format(zScore, props.rules.amountZScoreThreshold),
        )
    }
}
