package com.fintech.fraud.domain

import java.math.BigDecimal
import java.time.Instant

/** Verification of Payee outcome, if available at decision time. */
enum class VopResult { MATCH, CLOSE_MATCH, NO_MATCH, NOT_AVAILABLE }

/** Counters read from Redis for the configured sliding window. */
data class VelocitySnapshot(
    val windowSeconds: Long,
    val paymentCount: Long,
    val totalAmount: BigDecimal,
)

/**
 * Beneficiary-side intelligence for the receiving account (mule detection).
 * TODO: source from a payee-risk / network-intelligence service.
 */
data class PayeeRiskProfile(
    val iban: String,
    /** Distinct unrelated senders who credited this account in the look-back window. */
    val distinctInboundSenders: Int = 0,
    val inboundCredits: Int = 0,
    /** Share of inbound funds moved on again shortly after receipt (0.0-1.0). */
    val onwardTransferRatio: Double = 0.0,
    val lookbackHours: Int = 6,
    val flaggedMule: Boolean = false,
)

/**
 * Payment enriched with customer baseline, payee history and velocity context.
 * Published on `payments.enriched`.
 */
data class EnrichedPayment(
    val payment: Payment,
    val customer: Customer,
    val isNewPayee: Boolean,
    val vopResult: VopResult = VopResult.NOT_AVAILABLE,
    val velocity: VelocitySnapshot,
    val payeeRisk: PayeeRiskProfile = PayeeRiskProfile(iban = payment.creditorIban),
    val enrichedAt: Instant = Instant.now(),
)
