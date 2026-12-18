package com.fintech.fraud.velocity

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.VelocitySnapshot
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration

/**
 * Redis sorted-set (ZSET) sliding window, one key per customer: `fraud:velocity:<customerId>`.
 *
 * - member = `<paymentId>:<amount>` (unique per payment, so identical amounts in the same millisecond never collide)
 * - score  = payment timestamp in epoch millis
 *
 * Per payment: ZREMRANGEBYSCORE (prune entries older than the window) -> ZADD -> EXPIRE (window + 60s)
 * -> ZRANGEBYSCORE (read the window) -> count + sum amounts.
 *
 * The window is anchored on the payment's own timestamp (event time), so replayed / re-based feeds and
 * out-of-order deliveries are measured consistently.
 *
 * If Redis is unavailable the tracker logs a warning, opens a short circuit breaker (so a dead Redis does
 * not add a connect timeout to every payment) and falls back to an in-process [InMemoryVelocityWindow].
 * The Kafka consumer never fails because of Redis.
 */
@Component
class RedisVelocityTracker(
    private val redis: StringRedisTemplate,
    private val props: FraudEngineProperties,
    private val clock: Clock,
) : VelocityTracker {

    @Autowired
    constructor(redis: StringRedisTemplate, props: FraudEngineProperties) : this(redis, props, Clock.systemUTC())

    private val log = LoggerFactory.getLogger(javaClass)
    private val fallback = InMemoryVelocityWindow()

    @Volatile private var redisDownUntilMillis: Long = 0
    @Volatile private var degraded: Boolean = false

    /** True while the tracker is serving snapshots from the in-memory fallback. */
    val isDegraded: Boolean get() = degraded

    override fun recordAndSnapshot(payment: Payment): VelocitySnapshot {
        val windowSeconds = props.velocity.windowSeconds
        val nowMillis = clock.millis()
        if (nowMillis < redisDownUntilMillis) {
            return fallback.recordAndSnapshot(payment, windowSeconds)
        }
        return try {
            val snapshot = recordInRedis(payment, windowSeconds)
            if (degraded) {
                log.info("Redis velocity window reachable again; leaving in-memory fallback")
                degraded = false
            }
            // Keep the fallback warm so a later Redis outage does not reset every customer to zero.
            fallback.record(payment, windowSeconds)
            snapshot
        } catch (e: Exception) {
            redisDownUntilMillis = nowMillis + CIRCUIT_OPEN_MILLIS
            if (!degraded) {
                log.warn(
                    "Redis velocity window unavailable ({}: {}); using in-memory fallback for the next {} ms",
                    e.javaClass.simpleName, e.message, CIRCUIT_OPEN_MILLIS,
                )
            } else {
                log.debug("Redis velocity window still unavailable: {}", e.message)
            }
            degraded = true
            fallback.recordAndSnapshot(payment, windowSeconds)
        }
    }

    private fun recordInRedis(payment: Payment, windowSeconds: Long): VelocitySnapshot {
        val key = key(payment.debtorCustomerId)
        val score = payment.initiatedAt.toEpochMilli().toDouble()
        val cutoff = payment.initiatedAt.toEpochMilli() - windowSeconds * 1000
        val zset = redis.opsForZSet()

        // 1) prune everything strictly older than the window start
        zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (cutoff - 1).toDouble())
        // 2) add this payment and let idle keys expire on their own
        zset.add(key, member(payment), score)
        redis.expire(key, Duration.ofSeconds(windowSeconds + KEY_TTL_GRACE_SECONDS))
        // 3) read the window back and aggregate
        val members = zset.rangeByScore(key, cutoff.toDouble(), Double.POSITIVE_INFINITY) ?: emptySet()
        var total = BigDecimal.ZERO
        for (m in members) total = total.add(amountOf(m))
        return VelocitySnapshot(windowSeconds = windowSeconds, paymentCount = members.size.toLong(), totalAmount = total)
    }

    companion object {
        const val KEY_PREFIX = "fraud:velocity:"
        const val KEY_TTL_GRACE_SECONDS = 60L
        const val CIRCUIT_OPEN_MILLIS = 30_000L

        fun key(customerId: String): String = KEY_PREFIX + customerId

        fun member(payment: Payment): String = "${payment.paymentId}:${payment.amount.toPlainString()}"

        fun amountOf(member: String): BigDecimal =
            member.substringAfterLast(':', "0").toBigDecimalOrNull() ?: BigDecimal.ZERO
    }
}
