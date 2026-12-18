package com.fintech.fraud.ingestion

import com.fasterxml.jackson.databind.JsonNode
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.PaymentRail
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** A source transaction after parsing, before conversion to [Payment]. */
data class SourceTransaction(
    val sourceId: String,
    val accountRef: String,
    val ownerName: String?,
    val amount: BigDecimal, // signed: negative = debit (money out)
    val currency: String,
    val description: String?,
    val bookedAt: Instant,
    val counterpartyName: String? = null,
    val counterpartyAccount: String? = null,
    val source: String,
)

/** Parses Open Banking JSON payloads (Algoan sample format, TrueLayer Data API format) and maps them to [Payment]. */
class OpenBankingTransactionNormalizer {

    /**
     * Algoan fake-open-banking-data format:
     * `{"accounts":[{"iban":..,"owners":[{"name":..}],"currency":..,"transactions":[{"amount":..,"description":..,"dates":{"debitedAt":..}}]}]}`
     * Transactions have no native id, so a stable id is derived from account + date + amount + description + occurrence.
     */
    fun parseAlgoan(root: JsonNode, accountIndex: Int = 0): List<SourceTransaction> {
        val accounts = root.path("accounts")
        if (!accounts.isArray || accounts.size() == 0) return emptyList()
        val account = accounts[accountIndex.coerceIn(0, accounts.size() - 1)]
        val iban = account.path("iban").asText("").ifBlank { account.path("name").asText("UNKNOWN") }
        val owner = account.path("owners").firstOrNull()?.path("name")?.asText(null)
        val accountCurrency = account.path("currency").asText("EUR")
        val occurrences = HashMap<String, Int>()

        return account.path("transactions").mapNotNull { tx ->
            val amount = tx.path("amount").takeIf { it.isNumber }?.decimalValue() ?: return@mapNotNull null
            val dateText = tx.path("dates").path("debitedAt").asText(null)
                ?: tx.path("dates").path("bookedAt").asText(null)
                ?: return@mapNotNull null
            val bookedAt = parseInstant(dateText) ?: return@mapNotNull null
            val description = tx.path("description").asText(null)
            val key = "$iban|$dateText|$amount|$description"
            val n = occurrences.merge(key, 1, Int::plus)!! - 1
            SourceTransaction(
                sourceId = "algoan-" + sha256("$key|$n").take(32),
                accountRef = iban,
                ownerName = owner,
                amount = amount,
                currency = tx.path("currency").asText(accountCurrency),
                description = description,
                bookedAt = bookedAt,
                source = "ALGOAN",
            )
        }.sortedBy { it.bookedAt }
    }

    /**
     * TrueLayer Data API `GET /data/v1/accounts/{account_id}/transactions` format:
     * `{"results":[{"transaction_id":..,"timestamp":..,"description":..,"amount":..,"currency":..,"transaction_type":"DEBIT"|"CREDIT", ...}]}`
     */
    fun parseTrueLayer(root: JsonNode, accountId: String): List<SourceTransaction> {
        return root.path("results").mapNotNull { tx ->
            val rawAmount = tx.path("amount").takeIf { it.isNumber }?.decimalValue() ?: return@mapNotNull null
            val type = tx.path("transaction_type").asText("").uppercase()
            // Normalise to signed amounts: DEBIT = money out (negative).
            val amount = when (type) {
                "DEBIT" -> rawAmount.abs().negate()
                "CREDIT" -> rawAmount.abs()
                else -> rawAmount
            }
            val ts = tx.path("timestamp").asText(null)?.let { parseInstant(it) } ?: return@mapNotNull null
            val id = tx.path("transaction_id").asText(null)
                ?: tx.path("normalised_provider_transaction_id").asText(null)
                ?: "tl-" + sha256("$accountId|$ts|$rawAmount|" + tx.path("description").asText("")).take(32)
            val meta = tx.path("meta")
            SourceTransaction(
                sourceId = "truelayer-$id",
                accountRef = accountId,
                ownerName = null,
                amount = amount,
                currency = tx.path("currency").asText("EUR"),
                description = tx.path("description").asText(null),
                bookedAt = ts,
                counterpartyName = meta.path("counter_party_preferred_name").asText(null),
                counterpartyAccount = meta.path("counter_party_account_number").asText(null)
                    ?: meta.path("counter_party_iban").asText(null),
                source = "TRUELAYER",
            )
        }.sortedBy { it.bookedAt }
    }

    /**
     * Converts a source transaction into a [Payment]. [timeShift] is added to the booked time
     * (used to rebase historical sandbox data to "now").
     */
    fun toPayment(tx: SourceTransaction, customerId: String, timeShift: Duration = Duration.ZERO): Payment {
        val description = tx.description.orEmpty()
        val instant = description.contains("INSTANT", ignoreCase = true)
        val counterparty = tx.counterpartyName ?: extractCounterparty(description) ?: "UNKNOWN"
        return Payment(
            paymentId = UUID.nameUUIDFromBytes(tx.sourceId.toByteArray(StandardCharsets.UTF_8)),
            endToEndId = tx.sourceId,
            debtorCustomerId = customerId,
            debtorIban = tx.accountRef,
            creditorName = counterparty,
            creditorIban = tx.counterpartyAccount ?: "UNKNOWN",
            amount = tx.amount.abs(),
            currency = tx.currency,
            rail = if (instant) PaymentRail.SEPA_INSTANT else PaymentRail.SEPA_CREDIT_TRANSFER,
            remittanceInfo = description.take(140).ifBlank { null },
            channel = "OPEN_BANKING_" + tx.source,
            initiatedAt = tx.bookedAt.plus(timeShift),
        )
    }

    /** Best-effort counterparty extraction from Dutch/English bank statement descriptions. */
    internal fun extractCounterparty(description: String): String? {
        if (description.isBlank()) return null
        val patterns = listOf(
            Regex("\\bVAN\\s+(.+?)\\s+(?:MEDEDELING|BANKREFERENTIE|$)"),
            Regex("\\b(?:NAAR|TO)\\s+(.+?)\\s+(?:MEDEDELING|OMSCHRIJVING|KENMERK|$)"),
            Regex("\\buur\\s+-\\s+(.+?)\\s+-\\s+[A-Z]{2}\\b"),
            Regex("^(?:SEPA INCASSO|DOMICILIERING|INCASSO|SEPA OVERBOEKING)\\s+(.+?)\\s+(?:MEDEDELING|SCHULDEISER|KENMERK|$)"),
        )
        for (p in patterns) {
            val m = p.find(description)
            if (m != null) return m.groupValues[1].trim().take(70).ifBlank { null }
        }
        return description.trim().take(70)
    }

    private fun parseInstant(text: String): Instant? = runCatching { Instant.parse(text) }.getOrElse {
        runCatching { LocalDate.parse(text.take(10)).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
    }

    companion object {
        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
