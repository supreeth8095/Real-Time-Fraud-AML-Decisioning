package com.fintech.fraud.iso20022

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.PaymentRail
import com.fintech.fraud.seed.SeedData
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.StringReader
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

/** Malformed, unsafe or incomplete ISO 20022 message. Mapped to 400 Bad Request by the API. */
class Iso20022ParseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Parses an ISO 20022 pacs.008 (FIToFICustomerCreditTransfer, e.g. pacs.008.001.08 as used by SEPA Instant /
 * TIPS / RT1) into the internal [Payment] model. Element matching is namespace-agnostic (local names), so
 * pacs.008.001.02 - .001.12 variants work as long as the usual element names are present.
 *
 * Hardened against XXE: DOCTYPE declarations are rejected outright, external entities / DTDs / schemas are
 * disabled and JAXP secure processing is on. Only the JDK XML parser is used.
 *
 * SEPA Instant messages carry exactly one CdtTrfTxInf; multi-transaction (batch) messages are rejected.
 */
@Component
class Iso20022Pacs008Parser {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * @param receivedAt when the message arrived; used when CreDtTm is missing or unusable.
     * CreDtTm older than [STALE_AFTER] (e.g. a static sample file) or more than [MAX_FUTURE_SKEW] in the future is
     * re-based to [receivedAt], so demo submissions do not distort the 10 s SLA latency metrics.
     */
    fun parse(xml: String, receivedAt: Instant = Instant.now()): Payment {
        if (xml.isBlank()) throw Iso20022ParseException("Request body is empty; expected an ISO 20022 pacs.008 XML document")
        if (xml.length > MAX_XML_CHARS) throw Iso20022ParseException("pacs.008 message too large (max $MAX_XML_CHARS characters)")

        val document = parseDocument(xml)
        val root = document.documentElement
        val namespace = root.namespaceURI.orEmpty()
        if (namespace.startsWith(ISO_NS_PREFIX) && !namespace.startsWith(ISO_NS_PREFIX + "pacs.008")) {
            throw Iso20022ParseException("Unsupported ISO 20022 message type '${namespace.removePrefix(ISO_NS_PREFIX)}'; expected pacs.008")
        }
        val transfer = if (root.localName == "FIToFICstmrCdtTrf") root else firstDescendant(root, "FIToFICstmrCdtTrf")
            ?: throw Iso20022ParseException("Not a pacs.008 message: FIToFICstmrCdtTrf element not found")

        val grpHdr = child(transfer, "GrpHdr")
        val msgId = text(grpHdr, "MsgId")
        val txs = children(transfer, "CdtTrfTxInf")
        if (txs.isEmpty()) throw Iso20022ParseException("pacs.008 message contains no CdtTrfTxInf transaction")
        if (txs.size > 1) {
            throw Iso20022ParseException("pacs.008 batch with ${txs.size} transactions is not supported; SEPA Instant messages carry exactly one CdtTrfTxInf")
        }
        val tx = txs.first()

        // --- identifiers
        val pmtId = child(tx, "PmtId")
        val uetr = text(pmtId, "UETR")
        val txId = text(pmtId, "TxId")
        val endToEndId = text(pmtId, "EndToEndId")?.takeUnless { it.equals("NOTPROVIDED", ignoreCase = true) }
        val paymentId = uetr?.let(::uuidOrNull)
            ?: uetr?.let(::nameUuid)
            ?: txId?.let(::nameUuid)
            ?: endToEndId?.let(::nameUuid)
            ?: UUID.randomUUID()

        // --- parties
        val dbtr = child(tx, "Dbtr")
        val debtorName = text(dbtr, "Nm")
        val debtorPartyId = child(dbtr, "Id")?.let { firstDescendant(it, "Othr") }?.let { text(it, "Id") }
        val debtorIban = text(child(child(tx, "DbtrAcct"), "Id"), "IBAN")?.let(SeedData::normaliseIban)
        val creditorName = text(child(tx, "Cdtr"), "Nm")
        val creditorIban = text(child(child(tx, "CdtrAcct"), "Id"), "IBAN")?.let(SeedData::normaliseIban)
        val creditorBic = child(child(tx, "CdtrAgt"), "FinInstnId")?.let { text(it, "BICFI") ?: text(it, "BIC") }

        // --- amount
        val amountEl = child(tx, "IntrBkSttlmAmt")
        val amountText = amountEl?.textContent?.trim()?.ifEmpty { null }
        val amount = amountText?.let {
            it.toBigDecimalOrNull() ?: throw Iso20022ParseException("IntrBkSttlmAmt '$it' is not a valid decimal amount")
        }
        val currency = amountEl?.getAttribute("Ccy")?.trim()?.uppercase()?.ifEmpty { null } ?: DEFAULT_CURRENCY
        if (!currency.matches(Regex("[A-Z]{3}"))) throw Iso20022ParseException("IntrBkSttlmAmt/@Ccy '$currency' is not an ISO 4217 code")

        // --- validation of required business fields
        val missing = buildList {
            if (creditorName == null) add("Cdtr/Nm")
            if (creditorIban == null) add("CdtrAcct/Id/IBAN")
            if (amount == null) add("IntrBkSttlmAmt")
        }
        if (missing.isNotEmpty()) throw Iso20022ParseException("pacs.008 is missing required field(s): ${missing.joinToString(", ")}")
        if (amount!! <= BigDecimal.ZERO) throw Iso20022ParseException("IntrBkSttlmAmt must be greater than zero")

        // --- scheme / timing
        val pmtTpInf = child(tx, "PmtTpInf") ?: child(grpHdr, "PmtTpInf")
        val localInstrument = text(child(pmtTpInf, "LclInstrm"), "Cd")
        val rail = if (localInstrument == null || localInstrument.equals("INST", ignoreCase = true)) {
            PaymentRail.SEPA_INSTANT
        } else {
            PaymentRail.SEPA_CREDIT_TRANSFER
        }
        val initiatedAt = resolveTimestamp(text(grpHdr, "CreDtTm"), receivedAt)
        val remittance = child(tx, "RmtInf")?.let { rmt -> children(rmt, "Ustrd").mapNotNull { it.textContent?.trim()?.ifEmpty { null } } }
            ?.joinToString(" ")?.ifEmpty { null }

        return Payment(
            paymentId = paymentId,
            endToEndId = endToEndId ?: txId ?: msgId ?: ("E2E-" + paymentId.toString().take(12).uppercase()),
            debtorCustomerId = debtorPartyId ?: debtorIban ?: debtorName ?: UNKNOWN_DEBTOR,
            debtorIban = debtorIban ?: "UNKNOWN",
            creditorName = creditorName!!,
            creditorIban = creditorIban!!,
            creditorBic = creditorBic,
            amount = amount,
            currency = currency,
            rail = rail,
            remittanceInfo = remittance,
            channel = CHANNEL,
            initiatedAt = initiatedAt,
        )
    }

    private fun resolveTimestamp(value: String?, receivedAt: Instant): Instant {
        val parsed = value?.let(::parseDateTime) ?: return receivedAt
        if (parsed.isBefore(receivedAt.minus(STALE_AFTER)) || parsed.isAfter(receivedAt.plus(MAX_FUTURE_SKEW))) {
            log.info("pacs.008 CreDtTm {} is outside the live window; re-basing to receipt time {}", parsed, receivedAt)
            return receivedAt
        }
        return parsed
    }

    private fun parseDateTime(value: String): Instant? =
        runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(value).toInstant(ZoneOffset.UTC) }.getOrNull()

    private fun parseDocument(xml: String): Document = try {
        newBuilder().parse(InputSource(StringReader(xml)))
    } catch (e: SAXParseException) {
        val reason = if (e.message.orEmpty().contains("DOCTYPE", ignoreCase = true)) {
            "DOCTYPE declarations and external entities are not allowed"
        } else {
            "line ${e.lineNumber}: ${e.message}"
        }
        throw Iso20022ParseException("Malformed or unsafe pacs.008 XML ($reason)", e)
    } catch (e: SAXException) {
        throw Iso20022ParseException("Malformed pacs.008 XML (${e.message})", e)
    }

    private fun newBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        return factory.newDocumentBuilder().apply {
            // Throw instead of printing "[Fatal Error]" lines to stderr.
            setErrorHandler(object : ErrorHandler {
                override fun warning(exception: SAXParseException) {}
                override fun error(exception: SAXParseException) { throw exception }
                override fun fatalError(exception: SAXParseException) { throw exception }
            })
        }
    }

    // ---------- namespace-agnostic DOM helpers ----------

    private fun Element.nameOf(): String = localName ?: tagName.substringAfter(':')

    private fun children(parent: Element?, name: String): List<Element> {
        if (parent == null) return emptyList()
        val nodes = parent.childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { it.nameOf() == name }
    }

    private fun child(parent: Element?, name: String): Element? = children(parent, name).firstOrNull()

    private fun text(parent: Element?, name: String): String? = child(parent, name)?.textContent?.trim()?.ifEmpty { null }

    private fun firstDescendant(parent: Element, name: String): Element? {
        val nodes = parent.getElementsByTagNameNS("*", name)
        if (nodes.length > 0) return nodes.item(0) as Element
        val plain = parent.getElementsByTagName(name)
        return if (plain.length > 0) plain.item(0) as Element else null
    }

    private fun uuidOrNull(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()
        ?.takeIf { value.length == 36 }

    /** Deterministic id for non-UUID references, so a redelivered message keeps the same paymentId. */
    private fun nameUuid(value: String): UUID = UUID.nameUUIDFromBytes("pacs008:$value".toByteArray(Charsets.UTF_8))

    companion object {
        const val CHANNEL = "ISO20022_PACS008"
        const val DEFAULT_CURRENCY = "EUR"
        const val UNKNOWN_DEBTOR = "UNKNOWN-DEBTOR"
        const val MAX_XML_CHARS = 1_000_000
        private const val ISO_NS_PREFIX = "urn:iso:std:iso:20022:tech:xsd:"
        val STALE_AFTER: Duration = Duration.ofHours(1)
        val MAX_FUTURE_SKEW: Duration = Duration.ofMinutes(5)
    }
}
