package com.fintech.fraud.seed

import com.fintech.fraud.domain.Customer
import com.fintech.fraud.domain.CustomerRiskTier
import com.fintech.fraud.domain.PayeeRiskProfile
import com.fintech.fraud.domain.VelocitySnapshot
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * In-memory seed data for demos and tests: customer profiles with different baselines and
 * velocity habits, plus beneficiary-side risk context.
 *
 * TODO: replace with Postgres-backed customer profiles, a payee-history table and Redis counters.
 */
@Component
class SeedData {

    data class SeededCustomer(
        val customer: Customer,
        val iban: String,
        /** Typical number of outgoing payments in the velocity window. */
        val typicalVelocity: VelocitySnapshot,
        val velocityProfile: String, // "LOW" or "HIGH"
    )

    private fun iban(value: String) = normaliseIban(value)

    val customers: Map<String, SeededCustomer> = listOf(
        // Regular retail customer, low velocity, pays rent and utilities
        SeededCustomer(
            customer = Customer(
                customerId = "CUST-1001",
                fullName = "Anna de Vries",
                riskTier = CustomerRiskTier.LOW,
                baselineAvgAmount = BigDecimal("250.00"),
                baselineStdDevAmount = BigDecimal("90.00"),
                knownPayees = setOf(iban("NL02ABNA0123456789"), iban("NL44INGB0001234567")),
                countryOfResidence = "NL",
            ),
            iban = iban("NL91ABNA0417164300"),
            typicalVelocity = VelocitySnapshot(windowSeconds = 300, paymentCount = 1, totalAmount = BigDecimal("180.00")),
            velocityProfile = "LOW",
        ),
        // Small-business owner: larger baseline, high payment velocity is normal for them
        SeededCustomer(
            customer = Customer(
                customerId = "CUST-1002",
                fullName = "Bram Bakker (Bakker Supplies)",
                riskTier = CustomerRiskTier.LOW,
                baselineAvgAmount = BigDecimal("1200.00"),
                baselineStdDevAmount = BigDecimal("450.00"),
                knownPayees = setOf(iban("NL02ABNA0123456789"), iban("DE02120300000000202051")),
                countryOfResidence = "NL",
            ),
            iban = iban("NL20RABO0300065264"),
            typicalVelocity = VelocitySnapshot(windowSeconds = 300, paymentCount = 4, totalAmount = BigDecimal("5200.00")),
            velocityProfile = "HIGH",
        ),
        // Low-spend customer with a small baseline
        SeededCustomer(
            customer = Customer(
                customerId = "CUST-1003",
                fullName = "Chloe Martin",
                riskTier = CustomerRiskTier.LOW,
                baselineAvgAmount = BigDecimal("80.00"),
                baselineStdDevAmount = BigDecimal("25.00"),
                knownPayees = setOf(iban("FR7630006000011234567890189")),
                countryOfResidence = "FR",
            ),
            iban = iban("FR1420041010050500013M02606"),
            typicalVelocity = VelocitySnapshot(windowSeconds = 300, paymentCount = 0, totalAmount = BigDecimal.ZERO),
            velocityProfile = "LOW",
        ),
        // Medium-risk customer
        SeededCustomer(
            customer = Customer(
                customerId = "CUST-1004",
                fullName = "David O'Connor",
                riskTier = CustomerRiskTier.MEDIUM,
                baselineAvgAmount = BigDecimal("500.00"),
                baselineStdDevAmount = BigDecimal("150.00"),
                knownPayees = setOf(iban("IE29AIBK93115212345678")),
                countryOfResidence = "IE",
            ),
            iban = iban("IE64IRCE92050112345678"),
            typicalVelocity = VelocitySnapshot(windowSeconds = 300, paymentCount = 2, totalAmount = BigDecimal("900.00")),
            velocityProfile = "LOW",
        ),
    ).associateBy { it.customer.customerId }

    /** Beneficiary accounts with mule-like inbound / onward-transfer behaviour. */
    val payeeRiskProfiles: Map<String, PayeeRiskProfile> = listOf(
        PayeeRiskProfile(
            iban = iban("LT121000011101001000"),
            distinctInboundSenders = 14,
            inboundCredits = 17,
            onwardTransferRatio = 0.95,
            lookbackHours = 6,
            flaggedMule = true,
        ),
    ).associateBy { it.iban }

    /** Stub sanctions list (fictional names and accounts). TODO: load the EU consolidated list. */
    val sanctionedNames: List<String> = listOf(
        "VIKTOR PETROV EXPORT",
        "NORTH STAR TRADING LLC",
    )
    val sanctionedIbans: Set<String> = setOf(iban("CY17002001280000001200527600"))

    fun findCustomer(customerId: String): SeededCustomer? = customers[customerId]

    fun payeeRisk(creditorIban: String): PayeeRiskProfile {
        val key = normaliseIban(creditorIban)
        return payeeRiskProfiles[key] ?: PayeeRiskProfile(iban = key)
    }

    companion object {
        fun normaliseIban(value: String): String = value.replace(" ", "").uppercase()
    }
}
