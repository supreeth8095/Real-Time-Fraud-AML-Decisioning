package com.fintech.fraud.velocity

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.VelocitySnapshot
import java.math.BigDecimal
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-instance fallback with the same semantics as the Redis ZSET window
 * (score = epoch millis, member = paymentId:amount). Used only while Redis is unavailable.
 */
class InMemoryVelocityWindow(private val maxCustomers: Int = 100_000) {

    /** customerId -> (epochMillis -> (member -> amount)) */
    private val windows = ConcurrentHashMap<String, TreeMap<Long, MutableMap<String, BigDecimal>>>()
    private val calls = AtomicLong()

    fun record(payment: Payment, windowSeconds: Long) {
        recordAndSnapshot(payment, windowSeconds)
    }

    fun recordAndSnapshot(payment: Payment, windowSeconds: Long): VelocitySnapshot {
        val ts = payment.initiatedAt.toEpochMilli()
        val cutoff = ts - windowSeconds * 1000
        val window = windows.computeIfAbsent(payment.debtorCustomerId) { TreeMap() }
        val snapshot = synchronized(window) {
            window.headMap(cutoff, false).clear()
            window.getOrPut(ts) { LinkedHashMap() }[RedisVelocityTracker.member(payment)] = payment.amount
            val inWindow = window.tailMap(cutoff, true).values
            var count = 0L
            var total = BigDecimal.ZERO
            for (bucket in inWindow) {
                count += bucket.size
                for (amount in bucket.values) total = total.add(amount)
            }
            VelocitySnapshot(windowSeconds = windowSeconds, paymentCount = count, totalAmount = total)
        }
        if (calls.incrementAndGet() % 1_000 == 0L || windows.size > maxCustomers) evictIdle(ts, windowSeconds)
        return snapshot
    }

    private fun evictIdle(nowMillis: Long, windowSeconds: Long) {
        val idleBefore = nowMillis - (windowSeconds + RedisVelocityTracker.KEY_TTL_GRACE_SECONDS) * 1000
        windows.entries.removeIf { (_, w) -> synchronized(w) { w.isEmpty() || w.lastKey() < idleBefore } }
        if (windows.size > maxCustomers) windows.clear() // hard memory bound; fallback only
    }
}
