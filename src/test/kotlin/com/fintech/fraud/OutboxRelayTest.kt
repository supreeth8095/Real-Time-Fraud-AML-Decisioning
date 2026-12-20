package com.fintech.fraud

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.outbox.OutboxEventEntity
import com.fintech.fraud.outbox.OutboxEventRepository
import com.fintech.fraud.outbox.OutboxRelay
import com.fintech.fraud.outbox.OutboxStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.data.domain.Pageable
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** Unit tests for the transactional outbox relay: PENDING -> SENT, retry with exponential backoff, FAILED. */
class OutboxRelayTest {

    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
        fun advance(d: Duration) { now = now.plus(d) }
    }

    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val start: Instant = Instant.parse("2026-12-20T00:00:00Z")
    private lateinit var clock: MutableClock
    private val rows = mutableListOf<OutboxEventEntity>()

    /** Dynamic proxy implementing only the repository methods the relay uses. */
    private fun fakeRepo(): OutboxEventRepository = Proxy.newProxyInstance(
        OutboxEventRepository::class.java.classLoader,
        arrayOf(OutboxEventRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "findDueEvents" -> {
                val now = args[0] as Instant
                val pageable = args[1] as Pageable
                rows.filter { it.status == OutboxStatus.PENDING && !it.nextAttemptAt.isAfter(now) }
                    .sortedWith(compareBy<OutboxEventEntity> { it.createdAt }.thenBy { it.id })
                    .take(pageable.pageSize)
            }
            "countByStatus" -> rows.count { it.status == args[0] }.toLong()
            "save" -> args[0].also { if (!rows.contains(it)) rows.add(it as OutboxEventEntity) }
            "toString" -> "FakeOutboxRepo"
            "hashCode" -> 1
            "equals" -> false
            else -> throw UnsupportedOperationException(method.name)
        }
    } as OutboxEventRepository

    private lateinit var repo: OutboxEventRepository
    private lateinit var producer: PaymentEventProducer
    private var failWith: Exception? = null
    private val calls = mutableListOf<Triple<RiskDecision, String, Long>>()

    private val dummyDecision = RiskDecision(
        paymentId = UUID.randomUUID(), endToEndId = "", action = DecisionAction.APPROVE, riskScore = 0, reasonCodes = emptyList(),
    )

    @BeforeEach
    fun setUp() {
        clock = MutableClock(start)
        rows.clear()
        repo = fakeRepo()
        failWith = null
        calls.clear()
        producer = mock(PaymentEventProducer::class.java)
        org.mockito.Mockito.doAnswer { inv ->
            calls.add(Triple(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)))
            failWith?.let { throw it }
            null
        }.`when`(producer).publishDecisionSync(
            org.mockito.ArgumentMatchers.any() ?: dummyDecision,
            org.mockito.ArgumentMatchers.anyString() ?: "",
            org.mockito.ArgumentMatchers.anyLong(),
        )
    }

    private fun relay(maxAttempts: Int = 10, enabled: Boolean = true) = OutboxRelay(
        repository = repo,
        producer = producer,
        objectMapper = mapper,
        clock = clock,
        enabled = enabled,
        batchSize = 50,
        maxAttempts = maxAttempts,
        baseBackoffMs = 2000,
        maxBackoffMs = 60000,
        sendTimeoutMs = 5000,
    )

    private fun event(key: String = "CUST-1", createdOffsetSec: Long = 0): OutboxEventEntity {
        val decision = dummyDecision.copy(paymentId = UUID.randomUUID(), endToEndId = "E2E-1", action = DecisionAction.HOLD, riskScore = 65, decidedAt = start)
        return OutboxEventEntity(
            id = (rows.size + 1).toLong(),
            aggregateId = decision.paymentId.toString(),
            topic = "decisions",
            messageKey = key,
            payload = mapper.writeValueAsString(decision),
            status = OutboxStatus.PENDING,
            nextAttemptAt = start,
            createdAt = start.plusSeconds(createdOffsetSec),
        ).also { rows.add(it) }
    }

    @Test
    fun `happy path publishes with broker ack and marks the event SENT`() {
        val e = event(key = "CUST-42")
        relay().relay()

        assertEquals(OutboxStatus.SENT, e.status)
        assertEquals(start, e.sentAt)
        assertNull(e.lastError)
        assertEquals(0, e.attempts)
        assertEquals(1, calls.size)
        assertEquals("CUST-42", calls[0].second)
        assertEquals(5000L, calls[0].third)
        assertEquals(e.aggregateId, calls[0].first.paymentId.toString())
        assertEquals(DecisionAction.HOLD, calls[0].first.action)
    }

    @Test
    fun `transient Kafka failure increments attempts, schedules exponential backoff, stays PENDING, then recovers`() {
        val e = event()
        failWith = ExecutionException(TimeoutException("broker ack timed out"))
        val r = relay()

        r.relay()
        assertEquals(OutboxStatus.PENDING, e.status)
        assertEquals(1, e.attempts)
        assertEquals("broker ack timed out", e.lastError)
        assertEquals(start.plusMillis(2000), e.nextAttemptAt) // 2000 * 2^0
        assertNull(e.sentAt)

        // Not due yet: a poll before nextAttemptAt does nothing.
        clock.advance(Duration.ofMillis(1000))
        r.relay()
        assertEquals(1, calls.size)
        assertEquals(1, e.attempts)

        // Second failure: backoff doubles to 4 s.
        clock.advance(Duration.ofMillis(1000))
        r.relay()
        assertEquals(2, e.attempts)
        assertEquals(clock.now.plusMillis(4000), e.nextAttemptAt)
        assertEquals(OutboxStatus.PENDING, e.status)

        // Broker is back: once due, the event is sent and marked SENT.
        failWith = null
        clock.advance(Duration.ofMillis(4000))
        r.relay()
        assertEquals(OutboxStatus.SENT, e.status)
        assertEquals(clock.now, e.sentAt)
        assertNull(e.lastError)
        assertEquals(2, e.attempts)
        assertEquals(3, calls.size)

        // SENT events are never re-sent.
        clock.advance(Duration.ofHours(1))
        r.relay()
        assertEquals(3, calls.size)
    }

    @Test
    fun `permanent failure reaching maxAttempts marks the event FAILED and keeps the row`() {
        val e = event()
        failWith = IllegalStateException("Kafka unavailable")
        val r = relay(maxAttempts = 3)

        r.relay()
        assertEquals(1, e.attempts)
        clock.advance(Duration.ofSeconds(2))
        r.relay()
        assertEquals(2, e.attempts)
        assertEquals(OutboxStatus.PENDING, e.status)
        clock.advance(Duration.ofSeconds(4))
        r.relay()

        assertEquals(3, e.attempts)
        assertEquals(OutboxStatus.FAILED, e.status)
        assertEquals("Kafka unavailable", e.lastError)
        assertNull(e.sentAt)
        assertEquals(1, rows.size)

        // FAILED rows are not retried automatically.
        failWith = null
        clock.advance(Duration.ofDays(1))
        r.relay()
        assertEquals(3, calls.size)
        assertEquals(OutboxStatus.FAILED, e.status)
    }

    @Test
    fun `backoff is exponential and capped at max backoff`() {
        val r = relay()
        assertEquals(listOf(2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L, 60000L), (1..8).map { r.backoffMs(it) })
    }

    @Test
    fun `events are relayed oldest first`() {
        event(key = "B", createdOffsetSec = 5)
        event(key = "A", createdOffsetSec = 0)
        relay().relay()
        assertEquals(listOf("A", "B"), calls.map { it.second })
        assertTrue(rows.all { it.status == OutboxStatus.SENT })
    }

    @Test
    fun `corrupt payload is recorded as a failure instead of crashing the scheduler`() {
        val e = event()
        e.payload = "{not json"
        relay().relay()
        assertEquals(1, e.attempts)
        assertEquals(OutboxStatus.PENDING, e.status)
        assertNotNull(e.lastError)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `disabled relay does nothing`() {
        val e = event()
        relay(enabled = false).relay()
        assertEquals(OutboxStatus.PENDING, e.status)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `repository errors never escape the scheduled loop`() {
        val broken = Proxy.newProxyInstance(
            OutboxEventRepository::class.java.classLoader,
            arrayOf(OutboxEventRepository::class.java),
        ) { _, method, _ -> if (method.name == "findDueEvents") throw RuntimeException("db down") else null } as OutboxEventRepository
        OutboxRelay(broken, producer, mapper, clock, true, 50, 10, 2000, 60000, 5000).relay()
    }
}
