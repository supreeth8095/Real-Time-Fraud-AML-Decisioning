package com.fintech.fraud.rules

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import com.fintech.fraud.domain.VopResult
import org.springframework.stereotype.Component

/**
 * Flags payments to a beneficiary the customer has never paid before and/or whose name fails
 * EPC-style Verification of Payee (classic APP-scam signal).
 */
@Component
class NewPayeeRule : FraudRule {
    override val name: String = "new-payee"
    override val category: RuleCategory = RuleCategory.PAYEE

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        val vopNoMatch = payment.vopResult == VopResult.NO_MATCH
        val vopCloseMatch = payment.vopResult == VopResult.CLOSE_MATCH
        val triggered = payment.isNewPayee || vopNoMatch || vopCloseMatch

        val score = when {
            vopNoMatch -> 35
            payment.isNewPayee && vopCloseMatch -> 25
            payment.isNewPayee -> 20
            vopCloseMatch -> 10
            else -> 0
        }
        val reason = when {
            vopNoMatch -> ReasonCode.VOP_NO_MATCH
            payment.isNewPayee -> ReasonCode.NEW_PAYEE
            else -> null
        }
        val detailNote = if (vopCloseMatch) " (minor beneficiary name discrepancy)" else ""
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = score,
            reasonCode = reason,
            details = "newPayee=${payment.isNewPayee}, vop=${payment.vopResult}$detailNote",
        )
    }
}
