package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.velocity.RedisVelocityTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyDouble
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ZSetOperations
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Redis ZSET sliding window, backed by an in-memory fake of ZSetOperations. */
class RedisVelocityTrackerTest {

    private val props = FraudEngineProperties(velocity = FraudEngineProperties.Velocity(windowSeconds = 300))
    private val t0: Instant = Instant.parse("2026-12-17T10:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)

    /** key -> (member -> score) */
    private val store = mutableMapOf<String, MutableMap<String, Double>>()
    private val expiries = mutableMapOf<String, Duration>()

    @Suppress("UNCHECKED_CAST")
    private val zset = mock(ZSetOperations::class.java) as ZSetOperations<String, String>
    private val redis = mock(StringRedisTemplate::class.java)

    init {
        `when`(redis.opsForZSet()).thenReturn(zset)
        `when`(redis.expire(anyString(), any(Duration::class.java))).thenAnswer { inv ->
            expiries[inv.getArgument(0)] = inv.getArgument(1)
            true
        }
        `when`(zset.removeRangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer { inv ->
            val m = store[inv.getArgument<String>(0)] ?: return@thenAnswer 0L
            val min = inv.getArgument<Double>(1)
            val max = inv.getArgument<Double>(2)
            val doomed = m.filterValues { it in min..max }.keys
            doomed.forEach { m.remove(it) }
            doomed.size.toLong()
        }
        `when`(zset.add(anyString(), anyString(), anyDouble())).thenAnswer { inv ->
            val m = store.getOrPut(inv.getArgument(0)) { mutableMapOf() }
            m.put(inv.getArgument(1), inv.getArgument(2)) == null
        }
        `when`(zset.rangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer { inv ->
            val m = store[inv.getArgument<String>(0)] ?: return@thenAnswer emptySet<String>()
            val min = inv.getArgument<Double>(1)
            val max = inv.getArgument<Double>(2)
            m.entries.filter { it.value in min..max }.sortedBy { it.value }.map { it.key }.toCollection(LinkedHashSet())
        }
    }

    private val tracker = RedisVelocityTracker(redis, props, clock)

    private fun payment(amount: String, at: Instant, customer: String = "CUST-1001", id: UUID = UUID.randomUUID()) = Payment(
        paymentId = id,
        endToEndId = "E2E-$id",
        debtorCustomerId = customer,
        debtorIban = "NL91ABNA0417164300",
        creditorName = "Payee",
        creditorIban = "NL02ABNA0123456789",
        amount = BigDecimal(amount),
        initiatedAt = at,
    )

    @Test
    fun `counts payments and sums EUR amounts inside the window`() {
        tracker.recordAndSnapshot(payment("100.00", t0))
        tracker.recordAndSnapshot(payment("250.50", t0.plusSeconds(30)))
        val snap = tracker.recordAndSnapshot(payment("49.50", t0.plusSeconds(60)))

        assertEquals(3, snap.paymentCount)
        assertEquals(0, BigDecimal("400.00").compareTo(snap.totalAmount), "total=${snap.totalAmount}")
        assertEquals(300, snap.windowSeconds)
        assertFalse(tracker.isDegraded)
    }

    @Test
    fun `uses one ZSET per customer with paymentId-amount members, epoch-milli scores and a TTL`() {
        val id = UUID.randomUUID()
        tracker.recordAndSnapshot(payment("12.30", t0, id = id))
        tracker.recordAndSnapshot(payment("99.00", t0, customer = "CUST-2002"))

        val key = "fraud:velocity:CUST-1001"
        assertEquals(mapOf("$id:12.30" to t0.toEpochMilli().toDouble()), store[key])
        assertEquals(1, store["fraud:velocity:CUST-2002"]!!.size)
        assertEquals(Duration.ofSeconds(360), expiries[key])
    }

    @Test
    fun `prunes payments that fall outside the sliding window`() {
        tracker.recordAndSnapshot(payment("1000.00", t0))
        tracker.recordAndSnapshot(payment("2000.00", t0.plusSeconds(100)))
        // 301 s after the first payment: the first one has left the 300 s window, the second has not.
        val snap = tracker.recordAndSnapshot(payment("10.00", t0.plusSeconds(301)))

        assertEquals(2, snap.paymentCount)
        assertEquals(0, BigDecimal("2010.00").compareTo(snap.totalAmount))
        assertEquals(2, store["fraud:velocity:CUST-1001"]!!.size, "expired member must be removed from Redis")

        // Exactly on the window boundary is still inside (inclusive).
        val boundary = tracker.recordAndSnapshot(payment("5.00", t0.plusSeconds(400)))
        assertEquals(3, boundary.paymentCount)
    }

    @Test
    fun `identical amounts in the same millisecond do not overwrite each other`() {
        repeat(4) { tracker.recordAndSnapshot(payment("500.00", t0)) }
        val snap = tracker.recordAndSnapshot(payment("500.00", t0))

        assertEquals(5, snap.paymentCount)
        assertEquals(0, BigDecimal("2500.00").compareTo(snap.totalAmount))
    }

    @Test
    fun `redelivered payment with the same id is counted once`() {
        val p = payment("75.00", t0)
        tracker.recordAndSnapshot(p)
        val snap = tracker.recordAndSnapshot(p)
        assertEquals(1, snap.paymentCount)
    }

    @Test
    fun `falls back to in-memory window when Redis throws and never propagates the error`() {
        val broken = mock(StringRedisTemplate::class.java)
        `when`(broken.opsForZSet()).thenThrow(RedisConnectionFailureException("Unable to connect to Redis"))
        val degraded = RedisVelocityTracker(broken, props, clock)

        degraded.recordAndSnapshot(payment("100.00", t0))
        degraded.recordAndSnapshot(payment("100.00", t0)) // same ms + amount, still distinct
        val snap = degraded.recordAndSnapshot(payment("300.00", t0.plusSeconds(10)))

        assertTrue(degraded.isDegraded)
        assertEquals(3, snap.paymentCount)
        assertEquals(0, BigDecimal("500.00").compareTo(snap.totalAmount))

        val expired = degraded.recordAndSnapshot(payment("1.00", t0.plusSeconds(1000)))
        assertEquals(1, expired.paymentCount, "fallback window prunes old payments too")

        // Circuit breaker: Redis is tried once, then skipped while the breaker is open.
        val redisCalls = mockingDetails(broken).invocations.count { it.method.name == "opsForZSet" }
        assertEquals(1, redisCalls)
    }

    @Test
    fun `fallback keeps counting payments recorded while Redis was healthy`() {
        var redisUp = true
        val flaky = mock(StringRedisTemplate::class.java)
        `when`(flaky.opsForZSet()).thenAnswer { if (redisUp) zset else throw RedisConnectionFailureException("down") }
        `when`(flaky.expire(anyString(), any(Duration::class.java))).thenReturn(true)
        val t = RedisVelocityTracker(flaky, props, clock)

        t.recordAndSnapshot(payment("10.00", t0))
        t.recordAndSnapshot(payment("20.00", t0.plusSeconds(1)))
        redisUp = false
        val snap = t.recordAndSnapshot(payment("30.00", t0.plusSeconds(2)))

        assertTrue(t.isDegraded)
        assertEquals(3, snap.paymentCount)
        assertEquals(0, BigDecimal("60.00").compareTo(snap.totalAmount))
    }
}
