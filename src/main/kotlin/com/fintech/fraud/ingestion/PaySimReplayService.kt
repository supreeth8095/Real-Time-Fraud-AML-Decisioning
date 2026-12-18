package com.fintech.fraud.ingestion

import com.fintech.fraud.kafka.PaymentEventProducer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.io.BufferedReader
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams a PaySim-format CSV line by line (constant memory) and republishes each relevant row
 * as a [com.fintech.fraud.domain.Payment] to `payments.raw` at a configurable rate.
 * Each row is published at most once per run (no looping), with timestamps derived from the PaySim step.
 *
 * Active when `fraud.ingestion.replay.enabled=true` or with the `replay` Spring profile.
 */
@Service
@ConditionalOnProperty(prefix = "fraud.ingestion.replay", name = ["enabled"], havingValue = "true")
class PaySimReplayService(
    private val props: IngestionProperties,
    private val producer: PaymentEventProducer,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(false)

    data class ReplayStats(val rowsRead: Long, val published: Long, val skipped: Long)

    @EventListener(ApplicationReadyEvent::class)
    fun startInBackground() {
        if (!running.compareAndSet(false, true)) return
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "paysim-replay").apply { isDaemon = true } }
        executor.submit {
            try {
                val delay = props.replay.startDelaySeconds
                if (delay > 0) Thread.sleep(delay * 1000)
                val stats = replayFile(File(props.replay.csvPath))
                log.info("PaySim replay finished: {}", stats)
            } catch (ex: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (ex: Exception) {
                log.error("PaySim replay failed", ex)
            } finally {
                running.set(false)
            }
        }
        executor.shutdown()
    }

    fun replayFile(file: File): ReplayStats {
        if (!file.isFile) {
            log.error("PaySim CSV not found: {} (set fraud.ingestion.replay.csv-path)", file.absolutePath)
            return ReplayStats(0, 0, 0)
        }
        log.info("Starting PaySim replay from {} at {} tps", file.absolutePath, props.replay.tps)
        return file.bufferedReader().use { replay(it) }
    }

    /** Replays from [reader]; separated from file handling for tests. */
    fun replay(reader: BufferedReader, replayStart: Instant = Instant.now()): ReplayStats {
        val cfg = props.replay
        val normalizer = PaySimNormalizer(cfg.baseTime, cfg.currency)
        val intervalMs = if (cfg.tps > 0) (1000.0 / cfg.tps).toLong() else 0L

        var rowsRead = 0L
        var published = 0L
        var skipped = 0L
        var rowNumber = 0L
        var currentStep = -1
        var indexInStep = 0L
        var shift: Duration? = null

        for (line in reader.lineSequence()) {
            if (line.isBlank()) continue
            if (line.trimStart().startsWith("step", ignoreCase = true)) continue
            rowNumber++
            rowsRead++
            if (cfg.maxRows > 0 && rowsRead > cfg.maxRows) break

            val record = normalizer.parseLine(line, rowNumber)
            if (record == null) {
                skipped++
                continue
            }
            if (record.step != currentStep) {
                currentStep = record.step
                indexInStep = 0
            } else {
                indexInStep++
            }
            if (record.type !in cfg.types) {
                skipped++
                continue
            }

            var ts = normalizer.timestampFor(record.step, indexInStep)
            if (cfg.rebaseTimestampsToNow) {
                if (shift == null) shift = Duration.between(ts, replayStart)
                ts = ts.plus(shift)
            }

            producer.publishRaw(normalizer.toPayment(record, ts))
            published++
            if (published % 1000 == 0L) log.info("PaySim replay: {} payments published", published)
            if (cfg.maxEvents > 0 && published >= cfg.maxEvents) break
            if (intervalMs > 0) Thread.sleep(intervalMs)
        }
        return ReplayStats(rowsRead, published, skipped)
    }
}
