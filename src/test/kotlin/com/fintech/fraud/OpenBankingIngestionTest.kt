package com.fintech.fraud

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.PaymentRail
import com.fintech.fraud.ingestion.IngestionProperties
import com.fintech.fraud.ingestion.OpenBankingSandboxPoller
import com.fintech.fraud.ingestion.OpenBankingTransactionNormalizer
import com.fintech.fraud.ingestion.SeenTransactionStore
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.persistence.DecisionAuditRepository
import org.mockito.Mockito.`when`
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.web.client.RestClient
import java.time.Instant

class OpenBankingIngestionTest {

    private val mapper = jacksonObjectMapper()
    private val normalizer = OpenBankingTransactionNormalizer()

    // Shape taken from algoan/fake-open-banking-data samples/nl/sarah_connor.json
    private val algoanJson = """
        {"accounts":[{"name":"Betaalrekening 01","iban":"NL02ABNA0123456789","currency":"EUR",
          "owners":[{"name":"Sarah Connor"}],
          "transactions":[
            {"currency":"EUR","dates":{"debitedAt":"2026-09-20T12:00:00.000Z"},
             "description":"Aankoop Maestro 03/02 - 10.14 uur - BOL.COM AMSTERDAM - NL Kaartnummer 6703 30XX XXXX X497 1","amount":-43.99},
            {"currency":"EUR","dates":{"debitedAt":"2026-10-14T12:00:00.000Z"},
             "description":"INSTANTOVERSCHRIJVING IN EURO VAN NEFAB BV MEDEDELING SALARIS NEFAB BV","amount":2581.45},
            {"currency":"EUR","dates":{"debitedAt":"2026-09-20T12:00:00.000Z"},
             "description":"SEPA INCASSO ALPHABET NEDERLAND MEDEDELING 101M3323222","amount":-78.89},
            {"currency":"EUR","dates":{"debitedAt":"2026-09-20T12:00:00.000Z"},
             "description":"SEPA INCASSO ALPHABET NEDERLAND MEDEDELING 101M3323222","amount":-78.89}
          ]}]}
    """.trimIndent()

    private val trueLayerJson = """
        {"results":[
          {"transaction_id":"tx-1","timestamp":"2026-12-01T10:00:00Z","description":"Payment to ACME","amount":-25.5,
           "currency":"GBP","transaction_type":"DEBIT"},
          {"transaction_id":"tx-2","timestamp":"2026-12-02T10:00:00Z","description":"Salary","amount":1000.0,
           "currency":"GBP","transaction_type":"CREDIT"}
        ]}
    """.trimIndent()

    @Test
    fun `parses Algoan transactions with stable ids and sorted by date`() {
        val txs = normalizer.parseAlgoan(mapper.readTree(algoanJson))
        assertEquals(4, txs.size)
        assertEquals(txs.map { it.bookedAt }.sorted(), txs.map { it.bookedAt })
        assertEquals("NL02ABNA0123456789", txs[0].accountRef)
        assertEquals("Sarah Connor", txs[0].ownerName)
        // identical rows get distinct ids via occurrence index, and ids are stable across parses
        val again = normalizer.parseAlgoan(mapper.readTree(algoanJson))
        assertEquals(txs.map { it.sourceId }, again.map { it.sourceId })
        assertEquals(4, txs.map { it.sourceId }.toSet().size)
    }

    @Test
    fun `normalizes an Algoan debit into a Payment`() {
        val txs = normalizer.parseAlgoan(mapper.readTree(algoanJson))
        val debit = txs.first { it.description!!.startsWith("SEPA INCASSO") }
        val p = normalizer.toPayment(debit, "OB-NL-SARAH-CONNOR")
        assertEquals("78.89", p.amount.toPlainString()) // absolute value of the debit
        assertEquals("ALPHABET NEDERLAND", p.creditorName)
        assertEquals("NL02ABNA0123456789", p.debtorIban)
        assertEquals("OB-NL-SARAH-CONNOR", p.debtorCustomerId)
        assertEquals(PaymentRail.SEPA_CREDIT_TRANSFER, p.rail)
        assertEquals(Instant.parse("2026-09-20T12:00:00Z"), p.initiatedAt)
        assertTrue(p.channel!!.startsWith("OPEN_BANKING_ALGOAN"))

        val card = normalizer.toPayment(txs.first { it.description!!.startsWith("Aankoop") }, "X")
        assertEquals("BOL.COM AMSTERDAM", card.creditorName)
    }

    @Test
    fun `parses TrueLayer transactions and signs amounts by type`() {
        val txs = normalizer.parseTrueLayer(mapper.readTree(trueLayerJson), "acc-1")
        assertEquals(2, txs.size)
        assertEquals(-1, txs[0].amount.signum())
        assertEquals(1, txs[1].amount.signum())
        assertEquals("truelayer-tx-1", txs[0].sourceId)
    }

    @Test
    fun `dedup store reports duplicates and stays bounded`() {
        val store = SeenTransactionStore(maxSize = 2)
        assertTrue(store.markIfNew("a"))
        assertFalse(store.markIfNew("a"))
        store.markIfNew("b")
        store.markIfNew("c")
        assertEquals(2, store.size())
    }

    private fun poller(producer: PaymentEventProducer, includeCredits: Boolean = false) = OpenBankingSandboxPoller(
        props = IngestionProperties(
            openBanking = IngestionProperties.OpenBanking(enabled = true, includeCredits = includeCredits, rebaseTimestampsToNow = false),
        ),
        producer = producer,
        objectMapper = mapper,
        restClientBuilder = RestClient.builder(),
    )

    private fun published(producer: PaymentEventProducer): List<Payment> =
        mockingDetails(producer).invocations.filter { it.method.name == "publishRaw" }.map { it.arguments[0] as Payment }

    @Test
    fun `poll publishes only new outgoing debits and skips already-seen transactions`() {
        val producer = mock(PaymentEventProducer::class.java)
        val poller = poller(producer)
        val txs = normalizer.parseAlgoan(mapper.readTree(algoanJson))

        // 4 transactions: 3 debits (one duplicated content, distinct occurrence) + 1 credit
        assertEquals(3, poller.publishNew(txs))
        // second poll of the same feed publishes nothing new
        assertEquals(0, poller.publishNew(txs))
        assertEquals(3, published(producer).size)
    }

    @Test
    fun `poll can include incoming credits when configured`() {
        val producer = mock(PaymentEventProducer::class.java)
        assertEquals(4, poller(producer, includeCredits = true).publishNew(normalizer.parseAlgoan(mapper.readTree(algoanJson))))
    }

    @Test
    fun `rebasing shifts the newest transaction to poll time and preserves spacing`() {
        val producer = mock(PaymentEventProducer::class.java)
        val p = OpenBankingSandboxPoller(
            props = IngestionProperties(
                openBanking = IngestionProperties.OpenBanking(enabled = true, includeCredits = true, rebaseTimestampsToNow = true),
            ),
            producer = producer,
            objectMapper = mapper,
            restClientBuilder = RestClient.builder(),
        )
        val now = Instant.parse("2026-12-17T04:00:00Z")
        p.publishNew(normalizer.parseAlgoan(mapper.readTree(algoanJson)), now)
        val out = published(producer)
        assertEquals(now, out.maxOf { it.initiatedAt })
    }

    @Test
    fun `transactions whose deterministic paymentId is already audited are skipped after a restart`() {
        val txs = normalizer.parseAlgoan(mapper.readTree(algoanJson))
        val debits = txs.filter { it.amount.signum() < 0 }
        assertEquals(3, debits.size)
        val auditedId = normalizer.toPayment(debits[0], "OB-NL-SARAH-CONNOR").paymentId

        val repo = mock(DecisionAuditRepository::class.java)
        org.mockito.Mockito.doAnswer { it.arguments[0] == auditedId }.`when`(repo).existsByPaymentId(auditedId)

        // Fresh poller = fresh in-memory SeenTransactionStore, like an app restart.
        val producer = mock(PaymentEventProducer::class.java)
        val restarted = OpenBankingSandboxPoller(
            props = IngestionProperties(
                openBanking = IngestionProperties.OpenBanking(enabled = true, includeCredits = false, rebaseTimestampsToNow = false),
            ),
            producer = producer,
            objectMapper = mapper,
            restClientBuilder = RestClient.builder(),
            auditRepository = repo,
        )
        assertEquals(2, restarted.publishNew(txs))
        val out = published(producer)
        assertEquals(2, out.size)
        assertTrue(out.none { it.paymentId == auditedId })
    }
}
