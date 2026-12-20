package com.fintech.fraud.vop

import com.fintech.fraud.domain.VopResult
import com.fintech.fraud.seed.SeedData
import org.springframework.stereotype.Service
import java.text.Normalizer

/**
 * EPC-style Verification of Payee (VoP) service aligned with the EU Instant Payments Regulation / PSR.
 * Matches a submitted beneficiary name against the registered account holder name for the target IBAN,
 * normalising diacritics, punctuation, European legal suffixes (BV, GmbH, NV, SA, Ltd, ...) and
 * Dutch/EU initials (e.g. "E. de Vries" vs "Emma de Vries").
 */
@Service
class VerificationOfPayeeService(seedData: SeedData = SeedData()) {

    /** Normalised IBAN -> registered legal account holder name. */
    private val directory: Map<String, String> = buildMap {
        seedData.customers.values.forEach { put(it.iban, it.customer.fullName) }
        // Known European beneficiary accounts used in seed data & demos.
        // Note: DE89370400440532013000 (NEW_PAYEE_STEP_UP demo) is intentionally absent so it yields NOT_AVAILABLE.
        put(SeedData.normaliseIban("NL02ABNA0123456789"), "Woningbouw Rent BV")
        put(SeedData.normaliseIban("NL44INGB0001234567"), "Vattenfall Energie NV")
        put(SeedData.normaliseIban("FR7630006000011234567890189"), "EDF France SA")
        put(SeedData.normaliseIban("IE29AIBK93115212345678"), "ESB Networks Ltd")
        put(SeedData.normaliseIban("LT121000011101001000"), "Fast Logistics UAB")
        put(SeedData.normaliseIban("DE02120300000000202051"), "Viktor Petrov Export")
        put(SeedData.normaliseIban("DE44500105175407324931"), "Müller Handel GmbH")
        put(SeedData.normaliseIban("NL13TEST0123456789"), "Emma de Vries")
    }

    /** Verifies [submittedName] against the registered holder of [creditorIban]. */
    fun verify(creditorIban: String, submittedName: String): VopResult {
        val iban = SeedData.normaliseIban(creditorIban)
        if (iban.isBlank() || iban == "UNKNOWN") return VopResult.NOT_AVAILABLE
        val registered = directory[iban] ?: return VopResult.NOT_AVAILABLE
        return compareNames(submittedName, registered)
    }

    /** Compares two account holder names using EPC-style normalisation and similarity bands. */
    fun compareNames(submittedName: String, registeredName: String): VopResult {
        val a = normalise(submittedName)
        val b = normalise(registeredName)
        if (a.isEmpty() || b.isEmpty()) return VopResult.NO_MATCH
        if (a == b) return VopResult.MATCH

        if (matchesWithInitials(a, b)) return VopResult.MATCH

        val sim = similarity(a, b)
        return when {
            sim >= MATCH_THRESHOLD -> VopResult.MATCH
            sim >= CLOSE_MATCH_THRESHOLD -> VopResult.CLOSE_MATCH
            else -> VopResult.NO_MATCH
        }
    }

    /**
     * Normalises an account holder name:
     * 1) Unicode NFD decomposition to strip diacritics (Müller -> MULLER, Café -> CAFE)
     * 2) Uppercase, strip punctuation, collapse whitespace
     * 3) Strip trailing/standalone European legal entity suffixes (BV, B V, GMBH, NV, SA, LTD, ...)
     */
    internal fun normalise(raw: String): String {
        val expanded = raw
            .replace("ß", "ss")
            .replace("ẞ", "SS")
            .replace("ø", "o").replace("Ø", "O")
            .replace("ł", "l").replace("Ł", "L")
            .replace("æ", "ae").replace("Æ", "AE")
            .replace("œ", "oe").replace("Œ", "OE")
        val decomposed = Normalizer.normalize(expanded, Normalizer.Form.NFD)
        val noDiacritics = COMBINING_MARKS.replace(decomposed, "")
        val cleaned = NON_ALNUM.replace(noDiacritics.uppercase(), " ").trim()
        val tokens = WHITESPACE.split(cleaned).filter { it.isNotBlank() }.toMutableList()
        stripLegalSuffixes(tokens)
        return tokens.joinToString(" ")
    }

    private fun stripLegalSuffixes(tokens: MutableList<String>) {
        // Handle multi-token suffixes like "B V" or "S R L" at the end first
        while (tokens.size >= 2) {
            val lastTwo = "${tokens[tokens.size - 2]} ${tokens.last()}"
            if (lastTwo in MULTI_TOKEN_SUFFIXES) {
                tokens.removeAt(tokens.size - 1)
                tokens.removeAt(tokens.size - 1)
            } else {
                break
            }
        }
        while (tokens.isNotEmpty() && tokens.last() in LEGAL_SUFFIXES) {
            tokens.removeAt(tokens.size - 1)
        }
    }

    /**
     * Handles Dutch/EU initials such as "E. de Vries" vs "Emma de Vries" or "J. A. Bakker" vs "Jan Anton Bakker":
     * all trailing surname tokens must match identically, and leading initial(s) must match the first letter(s)
     * of the corresponding given name(s).
     */
    private fun matchesWithInitials(a: String, b: String): Boolean {
        val ta = a.split(" ")
        val tb = b.split(" ")
        if (ta.size < 2 || ta.size != tb.size) return false
        if (ta.last() != tb.last()) return false
        var usedInitial = false
        for (i in 0 until ta.size - 1) {
            val x = ta[i]
            val y = tb[i]
            if (x == y) continue
            if ((x.length == 1 && y.startsWith(x)) || (y.length == 1 && x.startsWith(y))) {
                usedInitial = true
            } else {
                return false
            }
        }
        return usedInitial
    }

    /** Normalised Levenshtein similarity in [0.0, 1.0]. */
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

    companion object {
        const val MATCH_THRESHOLD = 0.95
        const val CLOSE_MATCH_THRESHOLD = 0.75

        private val COMBINING_MARKS = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val NON_ALNUM = Regex("[^A-Z0-9]+")
        private val WHITESPACE = Regex("\\s+")

        private val MULTI_TOKEN_SUFFIXES = setOf("B V", "N V", "S A", "S R L", "S P A", "Z O O")
        private val LEGAL_SUFFIXES = setOf(
            "BV", "GMBH", "NV", "SA", "SARL", "SAS", "LTD", "LIMITED", "PLC",
            "AG", "SPA", "SRL", "AB", "AS", "OY", "KFT", "ZOO", "UAB", "BVBA", "SE", "KG", "OHG", "SNC",
        )
    }
}
