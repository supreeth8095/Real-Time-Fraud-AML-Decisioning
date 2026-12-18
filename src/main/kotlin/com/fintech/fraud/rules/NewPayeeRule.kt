package com.fintech.fraud.rules

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import com.fintech.fraud.domain.VopResult
import org.springframework.stereotype.Component

/** Flags payments to a beneficiary the customer has never paid before (classic APP-scam signal). */
@Component
class NewPayeeRule : FraudRule {
    override val name: String = "new-payee"
    override val category: RuleCategory = RuleCategory.PAYEE

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        // TODO: weight by payee account age / mule-account intelligence; combine with VoP CLOSE_MATCH.
        val vopNoMatch = payment.vopResult == VopResult.NO_MATCH
        val triggered = payment.isNewPayee || vopNoMatch
        val reason = when {
            vopNoMatch -> ReasonCode.VOP_NO_MATCH
            payment.isNewPayee -> ReasonCode.NEW_PAYEE
            else -> null
        }
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = if (triggered) (if (vopNoMatch) 35 else 20) else 0,
            reasonCode = reason,
            details = "newPayee=${payment.isNewPayee}, vop=${payment.vopResult}",
        )
    }
}
