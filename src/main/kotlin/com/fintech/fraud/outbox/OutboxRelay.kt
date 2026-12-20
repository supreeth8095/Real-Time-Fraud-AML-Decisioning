package com.fintech.fraud.outbox

import com.fasterxml.jackson.databind.ObjectMapper
import com.fintech.fraud.domain.RiskDecision
import com.fintech.fraud.kafka.PaymentEventProducer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/**
 * Polls the `outbox_events` table and publishes due PENDING decision events to the `decisions` topic,
 * waiting for the Kafka broker acknowledgement before marking a row SENT.
 *
 * Delivery is at-least-once: if the broker acks but the app crashes before the row is marked SENT,
 * the event is re-sent on the next poll, so downstream consumers of `decisions` should deduplicate
 * on decisionId + action.
 *
 * Failures are retried with exponential backoff (baseBackoff * 2^(attempts-1), capped at maxBackoff).
 * After maxAttempts the row is marked FAILED and kept for ops inspection / manual requeue.
 */
@Component
class OutboxRelay(
    private val repository: OutboxEventRepository,
    private val producer: PaymentEventProducer,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    @Value("\${fraud.engine.outbox.enabled:true}") private val enabled: Boolean,
    @Value("\${fraud.engine.outbox.batch-size:50}") private val batchSize: Int,
    @Value("\${fraud.engine.outbox.max-attempts:10}") private val maxAttempts: Int,
    @Value("\${fraud.engine.outbox.base-backoff-ms:2000}") private val baseBackoffMs: Long,
    @Value("\${fraud.engine.outbox.max-backoff-ms:60000}") private val maxBackoffMs: Long,
    @Value("\${fraud.engine.outbox.send-timeout-ms:5000}") private val sendTimeoutMs: Long,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${fraud.engine.outbox.poll-interval-ms:2000}")
    fun relay() {
        if (!enabled) return
        try {
            relayOnce()
        } catch (ex: Exception) {
            // Never let a DB/broker problem kill the scheduler thread; the next tick retries.
            log.warn("Outbox relay poll failed: {}", ex.toString())
        }
    }

    /** Publishes one batch of due events. Returns the number of events marked SENT. */
    fun relayOnce(): Int {
        val due = repository.findDueEvents(clock.instant(), PageRequest.of(0, batchSize.coerceAtLeast(1)))
        var sent = 0
        for (event in due) {
            if (publishOne(event)) sent++
        }
        return sent
    }

    private fun publishOne(event: OutboxEventEntity): Boolean {
        try {
            val decision = objectMapper.readValue(event.payload, RiskDecision::class.java)
            producer.publishDecisionSync(decision, event.messageKey, sendTimeoutMs)
        } catch (ex: Exception) {
            recordFailure(event, ex)
            return false
        }
        event.status = OutboxStatus.SENT
        event.sentAt = clock.instant()
        event.lastError = null
        repository.save(event)
        log.debug("Outbox event {} ({}) sent to {}", event.eventId, event.aggregateId, event.topic)
        return true
    }

    private fun recordFailure(event: OutboxEventEntity, ex: Exception) {
        try {
            val cause = unwrap(ex)
            event.attempts += 1
            event.lastError = (cause.message ?: cause.javaClass.simpleName).take(500)
            if (event.attempts >= maxAttempts) {
                event.status = OutboxStatus.FAILED
                log.error(
                    "Outbox event {} for payment {} FAILED after {} attempts; kept for inspection. Last error: {}",
                    event.eventId, event.aggregateId, event.attempts, event.lastError,
                )
            } else {
                val backoff = backoffMs(event.attempts)
                event.nextAttemptAt = clock.instant().plus(Duration.ofMillis(backoff))
                log.warn(
                    "Outbox event {} for payment {} failed (attempt {}/{}), retrying in {} ms: {}",
                    event.eventId, event.aggregateId, event.attempts, maxAttempts, backoff, event.lastError,
                )
            }
            repository.save(event)
        } catch (saveEx: Exception) {
            log.warn("Could not record outbox failure for event {}: {}", event.eventId, saveEx.toString())
        }
    }

    /** min(baseBackoff * 2^(attempts-1), maxBackoff), computed without overflow. */
    fun backoffMs(attempts: Int): Long {
        var backoff = baseBackoffMs
        repeat((attempts - 1).coerceAtLeast(0)) {
            if (backoff >= maxBackoffMs) return maxBackoffMs
            backoff *= 2
        }
        return backoff.coerceAtMost(maxBackoffMs)
    }

    private fun unwrap(ex: Exception): Throwable {
        var t: Throwable = ex
        while ((t is java.util.concurrent.ExecutionException || t is java.lang.reflect.InvocationTargetException) && t.cause != null) {
            t = t.cause!!
        }
        return t
    }
}
