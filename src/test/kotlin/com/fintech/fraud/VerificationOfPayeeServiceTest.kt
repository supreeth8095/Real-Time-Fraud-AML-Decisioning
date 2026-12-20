package com.fintech.fraud

import com.fintech.fraud.domain.Customer
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.VelocitySnapshot
import com.fintech.fraud.domain.VopResult
import com.fintech.fraud.rules.NewPayeeRule
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.vop.VerificationOfPayeeService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class VerificationOfPayeeServiceTest {

    private val vop = VerificationOfPayeeService(SeedData())

    @Test
    fun `exact match returns MATCH`() {
        assertEquals(VopResult.MATCH, vop.verify("NL02 ABNA 0123 4567 89", "Woningbouw Rent BV"))
    }

    @Test
    fun `diacritics are normalised so Muller matches Müller`() {
        assertEquals(VopResult.MATCH, vop.verify("DE44500105175407324931", "Muller Handel GmbH"))
        assertEquals(VopResult.MATCH, vop.compareNames("Cafe Central", "Café Central"))
    }

    @Test
    fun `European legal entity suffixes are stripped before comparison`() {
        assertEquals(VopResult.MATCH, vop.verify("NL02ABNA0123456789", "Woningbouw Rent"))
        assertEquals(VopResult.MATCH, vop.verify("NL02ABNA0123456789", "Woningbouw Rent B.V."))
        assertEquals(VopResult.MATCH, vop.verify("DE44500105175407324931", "Müller Handel"))
        assertEquals(VopResult.MATCH, vop.verify("FR7630006000011234567890189", "EDF France"))
        assertEquals(VopResult.MATCH, vop.verify("IE29AIBK93115212345678", "ESB Networks Limited"))
    }

    @Test
    fun `Dutch and EU initials match full given names`() {
        assertEquals(VopResult.MATCH, vop.verify("NL13TEST0123456789", "E. de Vries"))
        assertEquals(VopResult.MATCH, vop.verify("NL91ABNA0417164300", "A. de Vries"))
    }

    @Test
    fun `minor typos return CLOSE_MATCH`() {
        assertEquals(VopResult.CLOSE_MATCH, vop.verify("NL02ABNA0123456789", "Woningbouw Rnt BV"))
        assertEquals(VopResult.CLOSE_MATCH, vop.verify("NL13TEST0123456789", "Emma de Vreis"))
    }

    @Test
    fun `completely different beneficiary name returns NO_MATCH`() {
        assertEquals(VopResult.NO_MATCH, vop.verify("NL02ABNA0123456789", "Totally Different Holding"))
    }

    @Test
    fun `unknown or unindexed IBAN returns NOT_AVAILABLE`() {
        assertEquals(VopResult.NOT_AVAILABLE, vop.verify("UNKNOWN", "Anyone"))
        assertEquals(VopResult.NOT_AVAILABLE, vop.verify("", "Anyone"))
        assertEquals(VopResult.NOT_AVAILABLE, vop.verify("DE89370400440532013000", "Secure Account Services"))
    }

    @Test
    fun `NewPayeeRule scores NO_MATCH and CLOSE_MATCH appropriately`() {
        val rule = NewPayeeRule()
        fun enriched(isNewPayee: Boolean, vopResult: VopResult) = EnrichedPayment(
            payment = Payment(
                endToEndId = "E2E-1",
                debtorCustomerId = "CUST-1",
                debtorIban = "NL91ABNA0417164300",
                creditorName = "Test",
                creditorIban = "NL02ABNA0123456789",
                amount = BigDecimal("100.00"),
            ),
            customer = Customer(customerId = "CUST-1", fullName = "Anna"),
            isNewPayee = isNewPayee,
            vopResult = vopResult,
            velocity = VelocitySnapshot(300, 1, BigDecimal("100.00")),
        )

        val noMatch = rule.evaluate(enriched(isNewPayee = false, vopResult = VopResult.NO_MATCH))
        assertTrue(noMatch.triggered)
        assertEquals(35, noMatch.scoreContribution)
        assertEquals(ReasonCode.VOP_NO_MATCH, noMatch.reasonCode)

        val closeNew = rule.evaluate(enriched(isNewPayee = true, vopResult = VopResult.CLOSE_MATCH))
        assertTrue(closeNew.triggered)
        assertEquals(25, closeNew.scoreContribution)
        assertEquals(ReasonCode.NEW_PAYEE, closeNew.reasonCode)

        val closeKnown = rule.evaluate(enriched(isNewPayee = false, vopResult = VopResult.CLOSE_MATCH))
        assertTrue(closeKnown.triggered)
        assertEquals(10, closeKnown.scoreContribution)
    }
}
