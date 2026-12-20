package com.fintech.fraud.service

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.Customer
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.PayeeRiskProfile
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.VelocitySnapshot
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.vop.VerificationOfPayeeService
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Stage 1 of the pipeline: payments.raw -> enrich -> payments.enriched.
 * Gathers the customer baseline, payee history, EPC-style VoP outcome, live Redis velocity snapshot
 * and merged seeded + live Redis receiver fan-in (mule) risk context.
 */
@Service
class EnrichmentService(
    private val producer: PaymentEventProducer,
    @Suppress("unused") private val redisTemplate: StringRedisTemplate,
    private val props: FraudEngineProperties,
    private val seedData: SeedData,
    private val vopService: VerificationOfPayeeService = VerificationOfPayeeService(seedData),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * @param liveVelocity live sliding-window snapshot from [com.fintech.fraud.velocity.VelocityTracker].
     * @param liveDistinctInboundSenders live distinct senders for the beneficiary IBAN from [com.fintech.fraud.velocity.PayeeFanInTracker].
     */
    fun enrichAndPublish(
        payment: Payment,
        liveVelocity: VelocitySnapshot? = null,
        liveDistinctInboundSenders: Int = 0,
    ) {
        val enriched = enrich(payment, liveVelocity, liveDistinctInboundSenders)
        producer.publishEnriched(enriched)
        log.debug("Enriched payment {} published (vop={}, fanIn={})", payment.paymentId, enriched.vopResult, enriched.payeeRisk.distinctInboundSenders)
    }

    fun enrich(
        payment: Payment,
        liveVelocity: VelocitySnapshot? = null,
        liveDistinctInboundSenders: Int = 0,
    ): EnrichedPayment {
        val seeded = seedData.findCustomer(payment.debtorCustomerId)
        val customer = seeded?.customer ?: defaultCustomer(payment.debtorCustomerId)
        val newPayee = isNewPayee(customer, payment.creditorIban)
        val velocity = velocitySnapshot(seeded?.typicalVelocity, liveVelocity)
        val vopResult = vopService.verify(payment.creditorIban, payment.creditorName)
        val payeeRisk = mergePayeeRisk(seedData.payeeRisk(payment.creditorIban), liveDistinctInboundSenders)

        return EnrichedPayment(
            payment = payment,
            customer = customer,
            isNewPayee = newPayee,
            vopResult = vopResult,
            velocity = velocity,
            payeeRisk = payeeRisk,
        )
    }

    private fun mergePayeeRisk(seeded: PayeeRiskProfile, liveDistinctInboundSenders: Int): PayeeRiskProfile {
        if (liveDistinctInboundSenders <= seeded.distinctInboundSenders) return seeded
        val liveLookbackHours = (props.mule.windowSeconds / 3600L).toInt().coerceAtLeast(1)
        return seeded.copy(
            distinctInboundSenders = liveDistinctInboundSenders,
            lookbackHours = maxOf(seeded.lookbackHours, liveLookbackHours),
        )
    }

    private fun defaultCustomer(customerId: String): Customer {
        log.info("No seeded profile for customer {}, using default baseline", customerId)
        return Customer(
            customerId = customerId,
            fullName = "UNKNOWN",
            baselineAvgAmount = BigDecimal("250.00"),
            baselineStdDevAmount = BigDecimal("100.00"),
        )
    }

    private fun isNewPayee(customer: Customer, creditorIban: String): Boolean {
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
