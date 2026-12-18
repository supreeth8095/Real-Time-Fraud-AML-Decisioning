package com.fintech.fraud.ingestion

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Instant

/** Configuration of the real-data feeds that publish into `payments.raw` (`fraud.ingestion.*`). */
@ConfigurationProperties(prefix = "fraud.ingestion")
data class IngestionProperties(
    val openBanking: OpenBanking = OpenBanking(),
    val replay: Replay = Replay(),
) {
    enum class Provider {
        /** Algoan fake-open-banking-data: public JSON on GitHub, dates refreshed by a daily cron. No API key. */
        ALGOAN,

        /** TrueLayer Data API sandbox: requires an OAuth access token and an account id. */
        TRUELAYER,
    }

    data class OpenBanking(
        val enabled: Boolean = false,
        val provider: Provider = Provider.ALGOAN,
        /** Source URL. Defaults depend on the provider when blank. */
        val url: String = "",
        /** Bearer token, only needed for TRUELAYER. */
        val accessToken: String = "",
        /** Account id, only needed for TRUELAYER. */
        val accountId: String = "",
        /** Spring cron expression (6 fields). Default: every hour at minute 5. */
        val cron: String = "0 5 * * * *",
        /** Poll once right after startup, in addition to the cron schedule. */
        val pollOnStartup: Boolean = true,
        /** Which Algoan persona/account to read (account index inside the JSON file). */
        val accountIndex: Int = 0,
        /** Customer id assigned to the account holder in emitted Payment events. */
        val customerId: String = "OB-NL-SARAH-CONNOR",
        /**
     * Re-base transaction timestamps so the newest transaction in the feed lands at poll time,
         * preserving the relative spacing. Makes a historical sandbox feed look like live traffic.
         */
        val rebaseTimestampsToNow: Boolean = true,
        /** Also publish incoming credits (positive amounts). Default false: only outgoing debits are payments. */
        val includeCredits: Boolean = false,
        /** Upper bound on remembered transaction ids used for deduplication. */
        val dedupCacheSize: Int = 50_000,
    ) {
        fun resolvedUrl(): String = url.ifBlank {
            when (provider) {
                Provider.ALGOAN ->
                    "https://raw.githubusercontent.com/algoan/fake-open-banking-data/main/samples/nl/sarah_connor.json"
                Provider.TRUELAYER ->
                    "https://api.truelayer-sandbox.com/data/v1/accounts/$accountId/transactions"
            }
        }
    }

    data class Replay(
        val enabled: Boolean = false,
        /** PaySim-format CSV path (file system path, relative to the working directory). */
        val csvPath: String = "data/paysim-sample.csv",
        /** Publish rate in transactions per second. */
        val tps: Double = 5.0,
        /** PaySim transaction types replayed as instant payments. */
        val types: Set<String> = setOf("TRANSFER", "CASH_OUT", "PAYMENT"),
        /** Wall-clock instant that PaySim step 1 starts at. */
        val baseTime: Instant = Instant.parse("2026-11-01T00:00:00Z"),
        /** Shift timestamps so that the first replayed transaction is stamped at replay start. */
        val rebaseTimestampsToNow: Boolean = true,
        /** 0 = no limit. */
        val maxEvents: Long = 0,
        /** Stop reading after this many CSV rows (0 = whole file). Useful for the full 6M-row dataset. */
        val maxRows: Long = 0,
        /** Currency label for PaySim amounts (the dataset uses an unspecified local currency). */
        val currency: String = "EUR",
        /** Delay before the replay starts after application startup, in seconds. */
        val startDelaySeconds: Long = 5,
    )
}
