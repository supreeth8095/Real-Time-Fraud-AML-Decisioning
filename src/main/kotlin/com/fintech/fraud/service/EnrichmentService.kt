package com.fintech.fraud.service

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Customer
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.VelocitySnapshot
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.seed.SeedData
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Stage 1 of the pipeline: payments.raw -> enrich -> payments.enriched.
 * Gathers the customer baseline, payee history, velocity snapshot and payee (mule) risk context.
 * Profiles come from [SeedData]; live velocity comes from the Redis ZSET sliding window (see RawPaymentConsumer).
 */
@Service
class EnrichmentService(
    private val producer: PaymentEventProducer,
    @Suppress("unused") private val redisTemplate: StringRedisTemplate,
    private val props: FraudEngineProperties,
    private val seedData: SeedData,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * @param liveVelocity live sliding-window snapshot from the [com.fintech.fraud.velocity.VelocityTracker]
     *        (Redis ZSET). Null when no live tracking is available (unit tests, offline demo runner).
     */
    fun enrichAndPublish(payment: Payment, liveVelocity: VelocitySnapshot? = null) {
        val enriched = enrich(payment, liveVelocity)
        producer.publishEnriched(enriched)
        log.debug("Enriched payment {} published", payment.paymentId)
    }

    fun enrich(payment: Payment, liveVelocity: VelocitySnapshot? = null): EnrichedPayment {
        val seeded = seedData.findCustomer(payment.debtorCustomerId)
        val customer = seeded?.customer ?: defaultCustomer(payment.debtorCustomerId)
        val newPayee = isNewPayee(customer, payment.creditorIban)
        val velocity = velocitySnapshot(seeded?.typicalVelocity, liveVelocity)

        // TODO: call Verification of Payee service and set vopResult.
        return EnrichedPayment(
            payment = payment,
            customer = customer,
            isNewPayee = newPayee,
            velocity = velocity,
            payeeRisk = seedData.payeeRisk(payment.creditorIban),
        )
    }

    private fun defaultCustomer(customerId: String): Customer {
        // TODO: load from a customer profile store (Postgres / Redis cache). Unknown customers get a neutral baseline.
        log.info("No seeded profile for customer {}, using default baseline", customerId)
        return Customer(
            customerId = customerId,
            fullName = "UNKNOWN",
            baselineAvgAmount = BigDecimal("250.00"),
            baselineStdDevAmount = BigDecimal("100.00"),
        )
    }

    private fun isNewPayee(customer: Customer, creditorIban: String): Boolean {
        // TODO: check payee history table in addition to the profile's known payees.
        return SeedData.normaliseIban(creditorIban) !in customer.knownPayees
    }

    /**
     * Live Redis window wins; seeded demo customers keep their pre-loaded "typical" activity as a floor
     * (per dimension max), so demo scenarios stay deterministic while real bursts still push the counters up.
     */
    private fun velocitySnapshot(seeded: VelocitySnapshot?, live: VelocitySnapshot?): VelocitySnapshot {
        val window = props.velocity.windowSeconds
        val base = seeded?.copy(windowSeconds = window)
        return when {
            live == null -> base ?: VelocitySnapshot(window, 0, BigDecimal.ZERO)
            base == null -> live.copy(windowSeconds = window)
            else -> VelocitySnapshot(
                windowSeconds = window,
                paymentCount = maxOf(base.paymentCount, live.paymentCount),
                totalAmount = base.totalAmount.max(live.totalAmount),
            )
        }
    }
}
