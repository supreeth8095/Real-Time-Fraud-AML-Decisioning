package com.fintech.fraud.velocity

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.seed.SeedData
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * Live receiver fan-in tracker backed by a Redis sorted set per beneficiary IBAN:
 * - key:    `fraud:mule:inbound:<normalisedCreditorIban>`
 * - score:  payment.initiatedAt (epoch millis)
 * - member: `<debtorCustomerId>` (ZADD updates an existing sender's timestamp, so ZCARD is exact distinct senders)
 *
 * Includes a 30-second circuit breaker + warm [InMemoryPayeeFanInWindow] fallback so a Redis outage
 * never stalls Kafka consumption or breaches the SEPA Instant SLA.
 */
@Component
class RedisPayeeFanInTracker(
    private val redis: StringRedisTemplate,
    private val props: FraudEngineProperties,
) : PayeeFanInTracker {

    private val log = LoggerFactory.getLogger(javaClass)
    private val fallback = InMemoryPayeeFanInWindow()
    private val retryRedisAfterMs = AtomicLong(0L)

    @Volatile
    private var degraded: Boolean = false

    internal var nowMillis: () -> Long = System::currentTimeMillis

    override fun recordAndCountDistinctSenders(payment: Payment): Int {
        val iban = SeedData.normaliseIban(payment.creditorIban)
        if (iban.isBlank() || iban == "UNKNOWN") return 0

        val windowSeconds = props.mule.windowSeconds
        // Always keep the in-memory fallback warm so a failover mid-window retains recent senders.
        val fallbackCount = fallback.recordAndCount(payment, windowSeconds)

        val now = nowMillis()
        if (now < retryRedisAfterMs.get()) {
            return fallbackCount
        }

        return try {
            val count = recordInRedis(iban, payment, windowSeconds)
            if (degraded) {
                log.info("Redis payee fan-in tracker recovered")
                degraded = false
            }
            count
        } catch (e: Exception) {
            retryRedisAfterMs.set(now + CIRCUIT_OPEN_MILLIS)
            if (!degraded) {
                log.warn(
                    "Redis payee fan-in tracker unavailable ({}: {}); using in-memory fallback for the next {} ms",
                    e.javaClass.simpleName, e.message, CIRCUIT_OPEN_MILLIS,
                )
            } else {
                log.debug("Redis payee fan-in tracker still unavailable: {}", e.message)
            }
            degraded = true
            fallbackCount
        }
    }

    private fun recordInRedis(normalisedIban: String, payment: Payment, windowSeconds: Long): Int {
        val key = key(normalisedIban)
        val ts = payment.initiatedAt.toEpochMilli()
        val cutoff = ts - windowSeconds * 1000
        val zset = redis.opsForZSet()

        // 1) prune senders whose latest payment is strictly older than the sliding window
        zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (cutoff - 1).toDouble())
        // 2) add/refresh this sender's timestamp; member = debtorCustomerId deduplicates repeat payments
        zset.add(key, payment.debtorCustomerId, ts.toDouble())
        // 3) expire idle keys automatically
        redis.expire(key, Duration.ofSeconds(windowSeconds + KEY_TTL_GRACE_SECONDS))
        // 4) ZCARD gives exact distinct senders in the window
        return (zset.zCard(key) ?: 0L).toInt()
    }

    companion object {
        const val KEY_PREFIX = "fraud:mule:inbound:"
        const val KEY_TTL_GRACE_SECONDS = 60L
        const val CIRCUIT_OPEN_MILLIS = 30_000L

        fun key(normalisedIban: String): String = KEY_PREFIX + SeedData.normaliseIban(normalisedIban)
    }
}
