package com.fintech.fraud

import com.fintech.fraud.ingestion.IngestionProperties
import com.fintech.fraud.ingestion.PaySimNormalizer
import com.fintech.fraud.ingestion.PaySimReplayService
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.kafka.PaymentEventProducer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import java.io.File
import java.time.Duration
import java.time.Instant

class PaySimIngestionTest {

    private val header =
        "step,type,amount,nameOrig,oldbalanceOrg,newbalanceOrig,nameDest,oldbalanceDest,newbalanceDest,isFraud,isFlaggedFraud"
    private val normalizer = PaySimNormalizer(Instant.parse("2026-11-01T00:00:00Z"))

    @Test
    fun `parses a PaySim row and skips header or malformed lines`() {
        assertNull(normalizer.parseLine(header, 0))
        assertNull(normalizer.parseLine("1,PAYMENT,bad", 1))

        val r = normalizer.parseLine("1,TRANSFER,181.0,C1305486145,181.0,0.0,C553264065,0.0,0.0,1,0", 3)
        assertNotNull(r)
        r!!
        assertEquals(1, r.step)
        assertEquals("TRANSFER", r.type)
        assertEquals("181.0", r.amount.toPlainString())
        assertEquals("C1305486145", r.nameOrig)
        assertEquals("C553264065", r.nameDest)
        assertTrue(r.isFraud)
        assertEquals(false, r.isFlaggedFraud)
    }

    @Test
    fun `maps steps to advancing hourly timestamps and keeps row order inside a step`() {
        val base = Instant.parse("2026-11-01T00:00:00Z")
        assertEquals(base, normalizer.timestampFor(1, 0))
        assertEquals(base.plusSeconds(5), normalizer.timestampFor(1, 5))
        assertEquals(base.plus(Duration.ofHours(1)), normalizer.timestampFor(2, 0))
        assertEquals(base.plus(Duration.ofHours(743)), normalizer.timestampFor(744, 0))
        assertTrue(normalizer.timestampFor(3, 10).isAfter(normalizer.timestampFor(3, 9)))
        assertTrue(normalizer.timestampFor(4, 0).isAfter(normalizer.timestampFor(3, 3599)))
    }

    @Test
    fun `normalizes a PaySim record into a Payment with source timestamp`() {
        val r = normalizer.parseLine("2,CASH_OUT,500.25,C111,500.25,0.0,C222,10.0,510.25,0,0", 7)!!
        val ts = normalizer.timestampFor(r.step, 0)
        val p = normalizer.toPayment(r, ts)
        assertEquals("C111", p.debtorCustomerId)
        assertEquals("C222", p.creditorName)
        assertEquals("500.25", p.amount.toPlainString())
        assertEquals(Instant.parse("2026-11-01T01:00:00Z"), p.initiatedAt)
        assertEquals("paysim-7", p.endToEndId)
        assertEquals("PAYSIM_REPLAY", p.channel)
        // deterministic id: same row -> same paymentId
        assertEquals(p.paymentId, normalizer.toPayment(r, ts).paymentId)
    }

    private fun publishedPayments(producer: PaymentEventProducer): List<Payment> =
        mockingDetails(producer).invocations
            .filter { it.method.name == "publishRaw" }
            .map { it.arguments[0] as Payment }

    private fun service(producer: PaymentEventProducer, replay: IngestionProperties.Replay) =
        PaySimReplayService(IngestionProperties(replay = replay), producer)

    @Test
    fun `replay publishes only selected types once, in order, via the producer`() {
        val producer = mock(PaymentEventProducer::class.java)
        val csv = listOf(
            header,
            "1,PAYMENT,100.0,C1,100.0,0.0,M1,0.0,0.0,0,0",
            "1,CASH_IN,50.0,C2,0.0,50.0,C3,0.0,0.0,0,0",
            "1,TRANSFER,181.0,C4,181.0,0.0,C5,0.0,0.0,1,0",
            "2,DEBIT,20.0,C6,20.0,0.0,C7,0.0,0.0,0,0",
            "2,CASH_OUT,300.0,C8,300.0,0.0,C9,0.0,300.0,0,0",
        ).joinToString("\n")

        val stats = service(producer, IngestionProperties.Replay(tps = 0.0, rebaseTimestampsToNow = false))
            .replay(csv.reader().buffered())

        assertEquals(5, stats.rowsRead)
        assertEquals(3, stats.published)
        assertEquals(2, stats.skipped)
        val payments = publishedPayments(producer)
        assertEquals(listOf("C1", "C4", "C8"), payments.map { it.debtorCustomerId })
        assertEquals(
            listOf(
                Instant.parse("2026-11-01T00:00:00Z"),
                Instant.parse("2026-11-01T00:00:02Z"),
                Instant.parse("2026-11-01T01:00:01Z"),
            ),
            payments.map { it.initiatedAt },
        )
    }

    @Test
    fun `replay rebases timestamps so the first published payment starts at replay start`() {
        val producer = mock(PaymentEventProducer::class.java)
        val csv = header + "\n5,TRANSFER,10.0,C1,10.0,0.0,C2,0.0,0.0,0,0\n6,TRANSFER,11.0,C3,11.0,0.0,C4,0.0,0.0,0,0\n"
        val start = Instant.parse("2026-12-17T04:00:00Z")
        service(producer, IngestionProperties.Replay(tps = 0.0, rebaseTimestampsToNow = true))
            .replay(csv.reader().buffered(), start)
        val payments = publishedPayments(producer)
        assertEquals(start, payments[0].initiatedAt)
        assertEquals(start.plus(Duration.ofHours(1)).plusSeconds(0), payments[1].initiatedAt)
    }

    @Test
    fun `replay respects maxEvents`() {
        val producer = mock(PaymentEventProducer::class.java)
        val csv = (1..10).joinToString("\n", prefix = header + "\n") { "1,PAYMENT,$it.0,C$it,100.0,0.0,M$it,0.0,0.0,0,0" }
        val stats = service(producer, IngestionProperties.Replay(tps = 0.0, maxEvents = 4)).replay(csv.reader().buffered())
        assertEquals(4, stats.published)
        assertEquals(4, publishedPayments(producer).size)
    }

    @Test
    fun `bundled PaySim starter slice parses and yields payments`() {
        val file = File("data/paysim-sample.csv")
        assertTrue(file.isFile, "data/paysim-sample.csv should exist")
        val producer = mock(PaymentEventProducer::class.java)
        val stats = service(producer, IngestionProperties.Replay(tps = 0.0)).replayFile(file)
        assertEquals(600, stats.rowsRead)
        assertTrue(stats.published > 0)
        val payments = publishedPayments(producer)
        assertEquals(stats.published, payments.size.toLong())
        // timestamps never go backwards
        payments.zipWithNext().forEach { (a, b) -> assertTrue(!b.initiatedAt.isBefore(a.initiatedAt)) }
        // no CASH_IN / DEBIT rows leak through
        assertTrue(payments.none { it.remittanceInfo!!.contains("type=CASH_IN") || it.remittanceInfo!!.contains("type=DEBIT") })
    }
}
