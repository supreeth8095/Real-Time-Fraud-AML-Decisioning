package com.fintech.fraud

import com.fintech.fraud.domain.PaymentRail
import com.fintech.fraud.iso20022.Iso20022Pacs008Parser
import com.fintech.fraud.iso20022.Iso20022ParseException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class Iso20022Pacs008ParserTest {

    private val parser = Iso20022Pacs008Parser()
    private val creDtTm = Instant.parse("2026-12-17T09:15:30.123Z") // = 10:15:30.123+01:00 in the sample
    private val sample: String = File("data/sample-pacs008.xml").readText()

    @Test
    fun `parses the namespaced pacs_008_001_08 sample into a Payment`() {
        val p = parser.parse(sample, receivedAt = creDtTm.plusMillis(150))

        assertEquals(UUID.fromString("7f3c9a2e-4b1d-4e8a-9c6f-2d5e8b1a7c34"), p.paymentId)
        assertEquals("E2E-RENT-DEC-2026", p.endToEndId)
        assertEquals("CUST-1001", p.debtorCustomerId)
        assertEquals("NL91ABNA0417164300", p.debtorIban)
        assertEquals("Woningbouw Rent BV", p.creditorName)
        assertEquals("NL02ABNA0123456789", p.creditorIban)
        assertEquals("ABNANL2A", p.creditorBic)
        assertEquals(0, BigDecimal("240.00").compareTo(p.amount))
        assertEquals("EUR", p.currency)
        assertEquals(PaymentRail.SEPA_INSTANT, p.rail)
        assertEquals("Rent December 2026", p.remittanceInfo)
        assertEquals(Iso20022Pacs008Parser.CHANNEL, p.channel)
        assertEquals(creDtTm, p.initiatedAt)
    }

    @Test
    fun `stale CreDtTm from a static sample is re-based to receipt time`() {
        val received = Instant.parse("2026-12-18T12:00:00Z")
        assertEquals(received, parser.parse(sample, receivedAt = received).initiatedAt)
    }

    @Test
    fun `namespace-less message with fallbacks for ids, debtor and currency`() {
        val xml = """
            <Document><FIToFICstmrCdtTrf>
              <GrpHdr><MsgId>MSG-1</MsgId><NbOfTxs>1</NbOfTxs></GrpHdr>
              <CdtTrfTxInf>
                <PmtId><EndToEndId>NOTPROVIDED</EndToEndId><TxId>TX-42</TxId></PmtId>
                <PmtTpInf><LclInstrm><Cd>CORE</Cd></LclInstrm></PmtTpInf>
                <IntrBkSttlmAmt>15.5</IntrBkSttlmAmt>
                <Dbtr><Nm>Jan Jansen</Nm></Dbtr>
                <DbtrAcct><Id><IBAN>nl20 rabo 0300 0652 64</IBAN></Id></DbtrAcct>
                <Cdtr><Nm>Bakkerij Smit</Nm></Cdtr>
                <CdtrAcct><Id><IBAN>NL44INGB0001234567</IBAN></Id></CdtrAcct>
              </CdtTrfTxInf>
            </FIToFICstmrCdtTrf></Document>
        """.trimIndent()
        val received = Instant.parse("2026-12-17T10:00:00Z")
        val p = parser.parse(xml, received)

        assertEquals(UUID.nameUUIDFromBytes("pacs008:TX-42".toByteArray()), p.paymentId, "TxId-derived, deterministic")
        assertEquals("TX-42", p.endToEndId)
        assertEquals("NL20RABO0300065264", p.debtorCustomerId, "falls back to the debtor IBAN")
        assertEquals("NL20RABO0300065264", p.debtorIban)
        assertEquals("EUR", p.currency)
        assertEquals(PaymentRail.SEPA_CREDIT_TRANSFER, p.rail)
        assertEquals(received, p.initiatedAt, "missing CreDtTm -> receipt time")
        assertNull(p.creditorBic)
        assertEquals(p.paymentId, parser.parse(xml, received).paymentId, "re-delivery keeps the same id")
    }

    @Test
    fun `prefixed namespace elements are matched by local name`() {
        val xml = sample.replace("<Document xmlns=", "<p:Document xmlns:p=")
            .replace(Regex("<(/?)(?!\\?|!|p:)([A-Za-z]+)"), "<$1p:$2")
        val p = parser.parse(xml, creDtTm)
        assertEquals("Woningbouw Rent BV", p.creditorName)
        assertEquals(0, BigDecimal("240.00").compareTo(p.amount))
    }

    @Test
    fun `missing required fields are reported together`() {
        val xml = sample
            .replace(Regex("<Cdtr>.*?</Cdtr>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<IntrBkSttlmAmt[^>]*>.*?</IntrBkSttlmAmt>"), "")
        val e = assertThrows(Iso20022ParseException::class.java) { parser.parse(xml) }
        assertTrue(e.message!!.contains("Cdtr/Nm"), e.message)
        assertTrue(e.message!!.contains("IntrBkSttlmAmt"), e.message)
        assertFalse(e.message!!.contains("CdtrAcct/Id/IBAN"), e.message)
    }

    @Test
    fun `zero, negative and non-numeric amounts are rejected`() {
        listOf("0.00", "-5.00", "abc").forEach { amount ->
            val xml = sample.replace(">240.00<", ">$amount<")
            assertThrows(Iso20022ParseException::class.java) { parser.parse(xml) }
        }
    }

    @Test
    fun `malformed, empty, wrong message type and batch messages are rejected`() {
        assertThrows(Iso20022ParseException::class.java) { parser.parse("<Document><FIToFICstmrCdtTrf>") }
        assertThrows(Iso20022ParseException::class.java) { parser.parse("   ") }
        assertThrows(Iso20022ParseException::class.java) { parser.parse("{\"amount\": 10}") }
        val pain001 = sample.replace("pacs.008.001.08", "pain.001.001.09")
        assertTrue(assertThrows(Iso20022ParseException::class.java) { parser.parse(pain001) }.message!!.contains("pain.001"))
        val tx = Regex("<CdtTrfTxInf>.*</CdtTrfTxInf>", RegexOption.DOT_MATCHES_ALL).find(sample)!!.value
        val batch = sample.replace(tx, tx + tx)
        assertTrue(assertThrows(Iso20022ParseException::class.java) { parser.parse(batch) }.message!!.contains("batch"))
    }

    @Test
    fun `XXE payloads are rejected without resolving entities`() {
        val secret = File.createTempFile("xxe-secret", ".txt").apply { writeText("TOP-SECRET-CONTENT"); deleteOnExit() }
        val xxe = """<?xml version="1.0"?>
            <!DOCTYPE Document [ <!ENTITY xxe SYSTEM "${secret.toURI()}"> ]>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"><FIToFICstmrCdtTrf>
              <GrpHdr><MsgId>X</MsgId></GrpHdr>
              <CdtTrfTxInf><PmtId><TxId>T</TxId></PmtId><IntrBkSttlmAmt Ccy="EUR">1.00</IntrBkSttlmAmt>
                <Cdtr><Nm>&xxe;</Nm></Cdtr><CdtrAcct><Id><IBAN>NL02ABNA0123456789</IBAN></Id></CdtrAcct>
              </CdtTrfTxInf></FIToFICstmrCdtTrf></Document>"""
        val e = assertThrows(Iso20022ParseException::class.java) { parser.parse(xxe) }
        assertTrue(e.message!!.contains("DOCTYPE"), e.message)
        assertFalse(e.message!!.contains("TOP-SECRET"))

        val billionLaughs = """<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;">]><Document>&lol2;</Document>"""
        assertThrows(Iso20022ParseException::class.java) { parser.parse(billionLaughs) }
    }

    @Test
    fun `sample file is present and well-formed`() {
        assertNotNull(parser.parse(sample))
    }
}
