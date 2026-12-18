package com.fintech.fraud.domain

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Raw payment instruction as received on `payments.raw`.
 * Modelled loosely on an ISO 20022 pacs.008 credit transfer.
 */
data class Payment(
    val paymentId: UUID = UUID.randomUUID(),
    val endToEndId: String,
    val debtorCustomerId: String,
    val debtorIban: String,
    val creditorName: String,
    val creditorIban: String,
    val creditorBic: String? = null,
    val amount: BigDecimal,
    val currency: String = "EUR",
    val rail: PaymentRail = PaymentRail.SEPA_INSTANT,
    val remittanceInfo: String? = null,
    val channel: String? = null, // e.g. MOBILE_APP, WEB, API
    val initiatedAt: Instant = Instant.now(),
)
