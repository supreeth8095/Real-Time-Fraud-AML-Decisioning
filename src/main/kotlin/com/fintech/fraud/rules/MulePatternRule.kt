package com.fintech.fraud.rules

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import org.springframework.stereotype.Component

/**
 * AML rule: flags payments to beneficiary accounts that behave like money mules, i.e. many
 * credits from unrelated senders in a few hours followed by rapid onward transfers.
 */
@Component
class MulePatternRule : FraudRule {
    override val name: String = "mule-pattern"
    override val category: RuleCategory = RuleCategory.AML

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        val risk = payment.payeeRisk
        // TODO: graph features (fan-in / fan-out), account age, cross-bank mule intelligence sharing.
        val behavioural = risk.distinctInboundSenders >= MIN_DISTINCT_SENDERS &&
            risk.onwardTransferRatio >= MIN_ONWARD_RATIO
        val triggered = risk.flaggedMule || behavioural
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = if (triggered) 45 else 0,
            reasonCode = if (triggered) ReasonCode.MULE_ACCOUNT_PATTERN else null,
            details = "distinctSenders=${risk.distinctInboundSenders}, onwardRatio=${risk.onwardTransferRatio}, " +
                "lookback=${risk.lookbackHours}h, flagged=${risk.flaggedMule}",
        )
    }

    private companion object {
        const val MIN_DISTINCT_SENDERS = 5
        const val MIN_ONWARD_RATIO = 0.8
    }
}
