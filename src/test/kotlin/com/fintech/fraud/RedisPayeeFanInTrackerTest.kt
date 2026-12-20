package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.rules.MulePatternRule
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.velocity.RedisPayeeFanInTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ZSetOperations
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

class RedisPayeeFanInTrackerTest {

    /** In-memory fake for the Redis ZSET commands used by RedisPayeeFanInTracker. */
    private class FakeZSetStore {
        val data = mutableMapOf<String, MutableMap<String, Double>>()
        var fail = false
        var calls = 0

        @Suppress("UNCHECKED_CAST")
        fun template(): StringRedisTemplate {
            val zset = mock(ZSetOperations::class.java) as ZSetOperations<String, String>
            val redis = mock(StringRedisTemplate::class.java)
            `when`(redis.opsForZSet()).thenReturn(zset)

            `when`(
                zset.removeRangeByScore(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyDouble(),
                    org.mockito.ArgumentMatchers.anyDouble(),
                ),
            ).thenAnswer { inv ->
                calls++
                if (fail) throw RedisConnectionFailureException("redis down")
                val key = inv.getArgument<String>(0)
                val max = inv.getArgument<Double>(2)
                val map = data[key] ?: return@thenAnswer 0L
                val before = map.size
                map.entries.removeIf { it.value <= max }
                (before - map.size).toLong()
            }

            `when`(
                zset.add(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyDouble(),
                ),
            ).thenAnswer { inv ->
                if (fail) throw RedisConnectionFailureException("redis down")
                val key = inv.getArgument<String>(0)
                val member = inv.getArgument<String>(1)
                val score = inv.getArgument<Double>(2)
                data.computeIfAbsent(key) { LinkedHashMap() }[member] = score
                true
            }

            `when`(zset.zCard(org.mockito.ArgumentMatchers.anyString())).thenAnswer { inv ->
                if (fail) throw RedisConnectionFailureException("redis down")
                val key = inv.getArgument<String>(0)
                (data[key]?.size ?: 0).toLong()
            }

            `when`(
                redis.expire(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO,
                ),
            ).thenReturn(true)

            return redis
        }
    }

    private lateinit var store: FakeZSetStore
    private lateinit var tracker: RedisPayeeFanInTracker
    private val props = FraudEngineProperties(mule = FraudEngineProperties.Mule(windowSeconds = 3600, fanInThreshold = 5))
    private val t0 = Instant.parse("2026-12-20T10:00:00Z")

    @BeforeEach
    fun setUp() {
        store = FakeZSetStore()
        tracker = RedisPayeeFanInTracker(store.template(), props)
    }

    private fun pay(sender: String, iban: String = "NL99MULE0000111122", at: Instant = t0) = Payment(
        paymentId = UUID.randomUUID(),
        endToEndId = "E2E-1",
        debtorCustomerId = sender,
        debtorIban = "NL00TEST0000000001",
        creditorName = "Suspicious Receiver",
        creditorIban = iban,
        amount = BigDecimal("400.00"),
        initiatedAt = at,
    )

    @Test
    fun `counts distinct senders per normalised IBAN and deduplicates repeat payments from same sender`() {
        assertEquals(1, tracker.recordAndCountDistinctSenders(pay("CUST-1", "NL99 MULE 0000 1111 22")))
        assertEquals(1, tracker.recordAndCountDistinctSenders(pay("CUST-1", "nl99mule0000111122", t0.plusSeconds(10))))
        assertEquals(2, tracker.recordAndCountDistinctSenders(pay("CUST-2", "NL99MULE0000111122", t0.plusSeconds(20))))
        assertEquals(3, tracker.recordAndCountDistinctSenders(pay("CUST-3", "NL99MULE0000111122", t0.plusSeconds(30))))
    }

    @Test
    fun `prunes senders older than the sliding window`() {
        assertEquals(1, tracker.recordAndCountDistinctSenders(pay("CUST-1", at = t0)))
        assertEquals(2, tracker.recordAndCountDistinctSenders(pay("CUST-2", at = t0.plusSeconds(1800))))
        // 3601s after t0: CUST-1 falls outside the 3600s window; CUST-2 + CUST-3 remain
        assertEquals(2, tracker.recordAndCountDistinctSenders(pay("CUST-3", at = t0.plusSeconds(3601))))
    }

    @Test
    fun `skips blank or UNKNOWN creditor IBAN without calling Redis`() {
        val redis = mock(StringRedisTemplate::class.java)
        val t = RedisPayeeFanInTracker(redis, props)
        assertEquals(0, t.recordAndCountDistinctSenders(pay("CUST-1", "UNKNOWN")))
        assertEquals(0, t.recordAndCountDistinctSenders(pay("CUST-1", "   ")))
        verifyNoInteractions(redis)
    }

    @Test
    fun `circuit breaker falls back to warm in-memory window when Redis fails and recovers after 30s`() {
        var clockMs = 1_000_000L
        tracker.nowMillis = { clockMs }

        assertEquals(1, tracker.recordAndCountDistinctSenders(pay("CUST-1", at = t0)))
        assertEquals(1, store.calls)

        // Redis fails -> opens circuit breaker, falls back to warm in-memory window (which already has CUST-1)
        store.fail = true
        assertEquals(2, tracker.recordAndCountDistinctSenders(pay("CUST-2", at = t0.plusSeconds(5))))
        assertEquals(2, store.calls)

        // Within 30s cooldown: Redis is NOT hammered
        clockMs += 10_000L
        assertEquals(3, tracker.recordAndCountDistinctSenders(pay("CUST-3", at = t0.plusSeconds(10))))
        assertEquals(2, store.calls)

        // After 30s cooldown + Redis healthy again: circuit closes and Redis resumes
        store.fail = false
        clockMs += 25_000L
        assertTrue(tracker.recordAndCountDistinctSenders(pay("CUST-4", at = t0.plusSeconds(15))) >= 2)
        assertEquals(3, store.calls)
    }

    @Test
    fun `five distinct senders dynamically trigger MulePatternRule through EnrichmentService`() {
        val seed = SeedData()
        val enrichment = EnrichmentService(mock(PaymentEventProducer::class.java), mock(StringRedisTemplate::class.java), props, seed)
        val rule = MulePatternRule(props)

        val iban = "DE55123456780000999988"
        var lastHit = rule.evaluate(enrichment.enrich(pay("CUST-A", iban), liveDistinctInboundSenders = 1))
        assertFalse(lastHit.triggered)

        var count = 0
        for (i in 1..5) {
            val p = pay("SENDER-$i", iban, t0.plusSeconds(i.toLong()))
            count = tracker.recordAndCountDistinctSenders(p)
            lastHit = rule.evaluate(enrichment.enrich(p, liveDistinctInboundSenders = count))
        }
        assertEquals(5, count)
        assertTrue(lastHit.triggered)
        assertEquals(ReasonCode.MULE_ACCOUNT_PATTERN, lastHit.reasonCode)
        assertEquals(45, lastHit.scoreContribution)
    }
}
