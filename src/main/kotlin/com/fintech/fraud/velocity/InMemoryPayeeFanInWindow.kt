package com.fintech.fraud.velocity

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.seed.SeedData
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-instance fallback with the same semantics as the Redis ZSET receiver fan-in window
 * (member = debtorCustomerId, score = latest epoch millis). Used only while Redis is unavailable.
 */
class InMemoryPayeeFanInWindow(private val maxPayees: Int = 100_000) {

    /** normalisedCreditorIban -> (debtorCustomerId -> latestEpochMillis) */
    private val windows = ConcurrentHashMap<String, MutableMap<String, Long>>()
    private val calls = AtomicLong()

    fun recordAndCount(payment: Payment, windowSeconds: Long): Int {
        val iban = SeedData.normaliseIban(payment.creditorIban)
        if (iban.isBlank() || iban == "UNKNOWN") return 0

        val ts = payment.initiatedAt.toEpochMilli()
        val cutoff = ts - windowSeconds * 1000
        val senders = windows.computeIfAbsent(iban) { LinkedHashMap() }
        val count = synchronized(senders) {
            senders.entries.removeIf { it.value < cutoff }
            val existing = senders[payment.debtorCustomerId]
            if (existing == null || ts > existing) {
                senders[payment.debtorCustomerId] = ts
            }
            senders.size
        }
        if (calls.incrementAndGet() % 1_000 == 0L || windows.size > maxPayees) evictIdle(ts, windowSeconds)
        return count
    }

    private fun evictIdle(nowMillis: Long, windowSeconds: Long) {
        val idleBefore = nowMillis - (windowSeconds + RedisPayeeFanInTracker.KEY_TTL_GRACE_SECONDS) * 1000
        windows.entries.removeIf { (_, map) ->
            synchronized(map) { map.isEmpty() || (map.values.maxOrNull() ?: Long.MIN_VALUE) < idleBefore }
        }
        if (windows.size > maxPayees) windows.clear()
    }
}
