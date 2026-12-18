package com.fintech.fraud.ingestion

import com.fasterxml.jackson.databind.ObjectMapper
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.persistence.DecisionAuditRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.http.HttpHeaders
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.Instant

/**
 * Scheduled poller for an Open Banking sandbox feed. Fetches account transactions, drops
 * transactions already published, normalises new ones into [com.fintech.fraud.domain.Payment]
 * and publishes them to `payments.raw`.
 *
 * Providers:
 * - ALGOAN (default): public JSON from github.com/algoan/fake-open-banking-data, whose dates are
 *   refreshed daily by a cron job. No authentication.
 * - TRUELAYER: TrueLayer Data API sandbox, needs `access-token` and `account-id`.
 *
 * Only created when `fraud.ingestion.open-banking.enabled=true`, so the app starts without any keys.
 */
@Component
@ConditionalOnProperty(prefix = "fraud.ingestion.open-banking", name = ["enabled"], havingValue = "true")
class OpenBankingSandboxPoller(
    private val props: IngestionProperties,
    private val producer: PaymentEventProducer,
    private val objectMapper: ObjectMapper,
    private val restClientBuilder: RestClient.Builder,
    /**
     * Optional persistent dedup: the in-memory [SeenTransactionStore] is lost on restart, but the
     * deterministic paymentIds are not, so without this check a restart re-publishes already-audited
     * transactions and creates duplicate decision_audit rows. Nullable default keeps unit tests simple;
     * Spring injects the repository bean at runtime.
     */
    private val auditRepository: DecisionAuditRepository? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val cfg = props.openBanking
    private val normalizer = OpenBankingTransactionNormalizer()
    private val seen = SeenTransactionStore(cfg.dedupCacheSize)
    private val restClient: RestClient = restClientBuilder.build()

    @EventListener(ApplicationReadyEvent::class)
    fun pollOnStartup() {
        if (cfg.pollOnStartup) poll()
    }

    @Scheduled(cron = "\${fraud.ingestion.open-banking.cron:0 5 * * * *}")
    fun scheduledPoll() = poll()

    /** Runs one poll cycle. Returns the number of payments published. */
    fun poll(): Int {
        val url = cfg.resolvedUrl()
        return try {
            val body = fetch(url) ?: return 0
            val root = objectMapper.readTree(body)
            val transactions = when (cfg.provider) {
                IngestionProperties.Provider.ALGOAN -> normalizer.parseAlgoan(root, cfg.accountIndex)
                IngestionProperties.Provider.TRUELAYER -> normalizer.parseTrueLayer(root, cfg.accountId)
            }
            publishNew(transactions)
        } catch (ex: Exception) {
            log.warn("Open Banking poll failed for {}: {}", url, ex.message)
            0
        }
    }

    private fun alreadyAudited(paymentId: java.util.UUID): Boolean =
        try {
            auditRepository?.existsByPaymentId(paymentId) == true
        } catch (ex: Exception) {
            // Never let a DB hiccup break the poller; fall back to in-memory dedup only.
            log.warn("Could not check decision_audit for payment {}: {}", paymentId, ex.message)
            false
        }

    private fun fetch(url: String): String? {
        val request = restClient.get().uri(url).header(HttpHeaders.ACCEPT, "application/json")
        if (cfg.provider == IngestionProperties.Provider.TRUELAYER) {
            if (cfg.accessToken.isBlank()) {
                log.warn("TrueLayer provider selected but fraud.ingestion.open-banking.access-token is empty; skipping poll")
                return null
            }
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + cfg.accessToken)
        }
        return request.retrieve().body(String::class.java)
    }

    /** Deduplicates, normalises and publishes. Visible for tests. */
    fun publishNew(transactions: List<SourceTransaction>, now: Instant = Instant.now()): Int {
        val candidates = transactions.filter { cfg.includeCredits || it.amount.signum() < 0 }
        val shift = if (cfg.rebaseTimestampsToNow && transactions.isNotEmpty()) {
            Duration.between(transactions.maxOf { it.bookedAt }, now)
        } else {
            Duration.ZERO
        }
        var published = 0
        var skippedAudited = 0
        for (tx in candidates) {
            if (!seen.markIfNew(tx.sourceId)) continue
            val payment = normalizer.toPayment(tx, cfg.customerId, shift)
            if (alreadyAudited(payment.paymentId)) {
                skippedAudited++
                continue
            }
            producer.publishRaw(payment)
            published++
        }
        log.info(
            "Open Banking poll ({}): {} transactions, {} candidates, {} new published, {} skipped (already audited)",
            cfg.provider, transactions.size, candidates.size, published, skippedAudited,
        )
        return published
    }

}
