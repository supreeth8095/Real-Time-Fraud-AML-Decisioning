package com.fintech.fraud.ingestion

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.PaymentRail
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One row of a PaySim CSV file. */
data class PaySimRecord(
    val rowNumber: Long,
    val step: Int,
    val type: String,
    val amount: BigDecimal,
    val nameOrig: String,
    val oldBalanceOrg: BigDecimal,
    val newBalanceOrig: BigDecimal,
    val nameDest: String,
    val oldBalanceDest: BigDecimal,
    val newBalanceDest: BigDecimal,
    val isFraud: Boolean,
    val isFlaggedFraud: Boolean,
)

/**
 * Parses PaySim CSV rows and maps them to [Payment].
 * Schema: step,type,amount,nameOrig,oldbalanceOrg,newbalanceOrig,nameDest,oldbalanceDest,newbalanceDest,isFraud,isFlaggedFraud
 * In PaySim 1 step = 1 hour of simulated time.
 */
class PaySimNormalizer(
    private val baseTime: Instant = Instant.parse("2026-11-01T00:00:00Z"),
    private val currency: String = "EUR",
) {
    /** Parses one CSV line. Returns null for the header, blank lines or malformed rows. */
    fun parseLine(line: String, rowNumber: Long): PaySimRecord? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("step", ignoreCase = true)) return null
        val f = trimmed.split(',')
        if (f.size < 11) return null
        return try {
            PaySimRecord(
                rowNumber = rowNumber,
                step = f[0].trim().toInt(),
                type = f[1].trim().uppercase(),
                amount = BigDecimal(f[2].trim()),
                nameOrig = f[3].trim(),
                oldBalanceOrg = BigDecimal(f[4].trim()),
                newBalanceOrig = BigDecimal(f[5].trim()),
                nameDest = f[6].trim(),
                oldBalanceDest = BigDecimal(f[7].trim()),
                newBalanceDest = BigDecimal(f[8].trim()),
                isFraud = f[9].trim() == "1",
                isFlaggedFraud = f[10].trim() == "1",
            )
        } catch (ex: NumberFormatException) {
            null
        }
    }

    /**
     * Maps a PaySim step to a timestamp: step 1 starts at [baseTime], each step adds one hour.
     * [indexInStep] is the row's position among rows of the same step and spreads rows across that hour
     * (one second apart, wrapping within the hour) so ordering inside a step is preserved.
     */
    fun timestampFor(step: Int, indexInStep: Long): Instant {
        val hourStart = baseTime.plus(Duration.ofHours((step - 1).coerceAtLeast(0).toLong()))
        return hourStart.plusSeconds(indexInStep % 3600)
    }

    fun toPayment(record: PaySimRecord, initiatedAt: Instant): Payment {
        val id = "paysim-" + record.rowNumber
        return Payment(
            paymentId = UUID.nameUUIDFromBytes(id.toByteArray(StandardCharsets.UTF_8)),
            endToEndId = id,
            debtorCustomerId = record.nameOrig,
            debtorIban = record.nameOrig,
            creditorName = record.nameDest,
            // PaySim ids starting with M are merchants.
            creditorIban = record.nameDest,
            amount = record.amount,
            currency = currency,
            rail = PaymentRail.SEPA_INSTANT,
            remittanceInfo = "paysim type=${record.type} step=${record.step} " +
                "origBalance=${record.oldBalanceOrg}->${record.newBalanceOrig} labelFraud=${record.isFraud}",
            channel = "PAYSIM_REPLAY",
            initiatedAt = initiatedAt,
        )
    }
}
