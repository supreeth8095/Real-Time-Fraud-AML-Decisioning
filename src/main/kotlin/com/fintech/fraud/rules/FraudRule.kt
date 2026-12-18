package com.fintech.fraud.rules

import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit

/**
 * A pluggable fraud / AML rule. Every Spring bean implementing this interface is picked up
 * automatically by [RuleEngine]. Rules must be stateless and fast (millisecond budget).
 */
interface FraudRule {
    val name: String
    val category: RuleCategory

    fun evaluate(payment: EnrichedPayment): RuleHit
}

/** Alias kept for readability in rule implementations. */
typealias RuleResult = RuleHit
