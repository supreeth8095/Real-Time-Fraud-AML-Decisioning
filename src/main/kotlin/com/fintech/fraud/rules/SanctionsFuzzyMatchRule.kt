package com.fintech.fraud.rules

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleCategory
import com.fintech.fraud.domain.RuleHit
import com.fintech.fraud.seed.SeedData
import org.springframework.stereotype.Component

/**
 * AML screening: fuzzy-matches the beneficiary name against a stub sanctions list (normalised
 * Levenshtein similarity) and checks the beneficiary IBAN against sanctioned accounts.
 * A hit is a hard stop (REJECT) because instant payments are irrevocable once settled.
 */
@Component
class SanctionsFuzzyMatchRule(
    private val props: FraudEngineProperties,
    private val seedData: SeedData,
) : FraudRule {
    override val name: String = "sanctions-fuzzy-match"
    override val category: RuleCategory = RuleCategory.SANCTIONS

    override fun evaluate(payment: EnrichedPayment): RuleResult {
        val candidate = normalise(payment.payment.creditorName)
        // TODO: token-set ratio, transliteration, alias handling, date-of-birth / country disambiguation.
        val bestName = seedData.sanctionedNames.maxOfOrNull { similarity(candidate, normalise(it)) } ?: 0.0
        val ibanHit = SeedData.normaliseIban(payment.payment.creditorIban) in seedData.sanctionedIbans
        val nameHit = bestName >= props.rules.sanctionsSimilarityThreshold
        val triggered = nameHit || ibanHit
        return RuleHit(
            ruleName = name,
            category = category,
            triggered = triggered,
            scoreContribution = if (triggered) 100 else 0,
            reasonCode = if (triggered) ReasonCode.SANCTIONS_MATCH else null,
            hardStop = triggered,
            details = "bestNameSimilarity=%.2f, ibanHit=%s".format(bestName, ibanHit),
        )
    }

    private fun normalise(name: String): String =
        name.uppercase().replace(Regex("[^A-Z0-9 ]"), "").replace(Regex("\\s+"), " ").trim()

    /** 1 - levenshtein / maxLength, in [0.0, 1.0]. */
    internal fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.length]
    }
}
