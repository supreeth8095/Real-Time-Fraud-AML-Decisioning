package com.fintech.fraud.rules

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

/**
 * Flags bursts of payments (count or cumulative amount) within the configured window.
 * The snapshot on [EnrichedPayment.velocity] is the live Redis ZSET sliding window recorded by
 * RawPaymentConsumer via RedisVelocityTracker (count and EUR sum include the current payment).
 */
@Component
class VelocityRule(
    @Suppress("unused") private val redisTemplate: StringRedisTemplate, // kept for constructor compatibility; window lives in RedisVelocityTracker
    private val props: FraudEngineProperties,
) : FraudRule {
    override val name: String = "velocity"
    override val category: RuleCategory = RuleCategory.VELOCITY

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        val v = payment.velocity
        val countBreach = v.paymentCount > props.velocity.maxCount
        val amountBreach = v.totalAmount > props.velocity.maxAmount
        val triggered = countBreach || amountBreach
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = if (triggered) 25 else 0,
            reasonCode = when {
                countBreach -> ReasonCode.VELOCITY_COUNT_BREACH
                amountBreach -> ReasonCode.VELOCITY_AMOUNT_BREACH
                else -> null
            },
            details = "window=${v.windowSeconds}s, count=${v.paymentCount}, total=${v.totalAmount}",
        )
    }
}
