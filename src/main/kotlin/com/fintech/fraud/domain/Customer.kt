package com.fintech.fraud.domain

import java.math.BigDecimal
import java.time.Instant

/** Customer profile plus behavioural baseline used by the scoring rules. */
data class Customer(
    val customerId: String,
    val fullName: String,
    val riskTier: CustomerRiskTier = CustomerRiskTier.LOW,
    /** Mean outgoing payment amount over the baseline window. */
    val baselineAvgAmount: BigDecimal = BigDecimal.ZERO,
    /** Standard deviation of outgoing payment amounts over the baseline window. */
    val baselineStdDevAmount: BigDecimal = BigDecimal.ZERO,
    /** Normalised IBANs the customer has successfully paid before. */
    val knownPayees: Set<String> = emptySet(),
    val countryOfResidence: String? = null,
    val baselineUpdatedAt: Instant? = null,
)
