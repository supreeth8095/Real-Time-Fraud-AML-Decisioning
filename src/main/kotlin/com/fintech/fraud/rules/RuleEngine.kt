package com.fintech.fraud.rules

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.domain.EnrichedPayment
import com.fintech.fraud.domain.ReasonCode
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.domain.RuleHit
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs every registered [FraudRule] in parallel on Java 21 virtual threads within a strict per-rule
 * SLA timeout, records per-rule Micrometer timers (`fraud.rule.eval.latency{rule=...}`), and aggregates
 * the hits into a 0-100 risk score plus triggered reason codes.
 */
@Component
class RuleEngine(
    private val rules: List<FraudRule>,
    private val props: FraudEngineProperties = FraudEngineProperties(),
    private val meterRegistry: MeterRegistry? = null,
) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    fun evaluate(payment: EnrichedPayment): RuleEvaluationResult {
        val timeoutMs = props.rules.perRuleTimeoutMs.coerceAtLeast(1L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)

        val futures: List<Pair<FraudRule, Future<RuleHit>>> = rules.map { rule ->
            rule to executor.submit(Callable { executeRule(rule, payment) })
        }

        val hits: List<RuleHit> = futures.map { (rule, future) ->
            val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(1L)
            try {
                future.get(remainingNanos, TimeUnit.NANOSECONDS)
            } catch (ex: TimeoutException) {
                future.cancel(true)
                log.warn(
                    "Rule {} timed out after {} ms for payment {}",
                    rule.name, timeoutMs, payment.payment.paymentId,
                )
                errorHit(rule, "Rule timed out after ${timeoutMs}ms")
            } catch (ex: ExecutionException) {
                val cause = ex.cause ?: ex
                log.error("Rule {} failed for payment {}", rule.name, payment.payment.paymentId, cause)
                errorHit(rule, cause.message ?: cause.javaClass.simpleName)
            } catch (ex: Exception) {
                future.cancel(true)
                log.error("Rule {} interrupted/failed for payment {}", rule.name, payment.payment.paymentId, ex)
                errorHit(rule, ex.message ?: ex.javaClass.simpleName)
            }
        }

        val score = hits.filter { it.triggered }.sumOf { it.scoreContribution }.coerceIn(0, 100)
        val reasons = hits.filter { it.triggered }.mapNotNull { it.reasonCode }.distinct()

        return RuleEvaluationResult(
            hits = hits,
            riskScore = score,
            reasonCodes = reasons,
            hardStop = hits.any { it.hardStop },
        )
    }

    private fun executeRule(rule: FraudRule, payment: EnrichedPayment): RuleHit {
        val sample = meterRegistry?.let { Timer.start(it) }
        return try {
            rule.evaluate(payment)
        } finally {
            if (sample != null) {
                sample.stop(
                    Timer.builder(RULE_LATENCY_METRIC)
                        .description("Per-rule evaluation latency")
                        .tag("rule", rule.name)
                        .register(meterRegistry),
                )
            }
        }
    }

    private fun errorHit(rule: FraudRule, details: String?): RuleHit = RuleHit(
        ruleName = rule.name,
        category = rule.category,
        triggered = true,
        scoreContribution = 0,
        reasonCode = ReasonCode.RULE_EVALUATION_ERROR,
        details = details,
    )

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        const val RULE_LATENCY_METRIC = "fraud.rule.eval.latency"
    }
}
