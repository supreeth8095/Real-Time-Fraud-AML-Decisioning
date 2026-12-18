package com.fintech.fraud.demo

import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.CommandLineRunner
import org.springframework.boot.ExitCodeGenerator
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import kotlin.system.exitProcess

/**
 * Demo runner, active only with `--spring.profiles.active=demo`.
 * Publishes the four scenario payments to `payments.raw`, waits for their audit records and
 * prints a results table, then shuts the application down.
 */
@Component
@Profile("demo")
class DemoScenarioRunner(
    private val generator: SyntheticDataGenerator,
    private val producer: PaymentEventProducer,
    private val auditRepository: DecisionAuditRepository,
    private val context: ConfigurableApplicationContext,
    @Value("\${fraud.demo.timeout-seconds:30}") private val timeoutSeconds: Long,
    @Value("\${fraud.demo.exit-after-run:true}") private val exitAfterRun: Boolean,
) : CommandLineRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    private data class Row(
        val preset: ScenarioPreset,
        val audit: DecisionAuditEntity?,
    )

    override fun run(args: Array<String>) {
        val payments = generator.allScenarioPayments()
        println()
        println("=== Instant Payment Fraud & AML Engine: demo scenarios ===")

        val pending = payments.map { (preset, payment) ->
            producer.publishRaw(payment)
            log.info("Published scenario {} as payment {}", preset.id, payment.paymentId)
            Triple(preset, payment.paymentId, Instant.now())
        }

        val deadline = Instant.now().plus(Duration.ofSeconds(timeoutSeconds))
        val rows = pending.map { (preset, paymentId, _) ->
            var audit: DecisionAuditEntity? = null
            while (audit == null && Instant.now().isBefore(deadline)) {
                audit = auditRepository.findByPaymentId(paymentId).firstOrNull()
                if (audit == null) Thread.sleep(250)
            }
            Row(preset, audit)
        }

        printTable(rows)

        val allPassed = rows.all { it.audit?.action == it.preset.expectedDecision }
        println(if (allPassed) "Result: all scenarios matched their expected decision." else "Result: mismatch or timeout, see table.")

        if (exitAfterRun) {
            val code = SpringApplication.exit(context, ExitCodeGenerator { if (allPassed) 0 else 1 })
            exitProcess(code)
        }
    }

    private fun printTable(rows: List<Row>) {
        val header = "%-22s | %-8s | %-8s | %5s | %-6s | %s".format(
            "SCENARIO", "EXPECTED", "ACTUAL", "SCORE", "RESULT", "REASON CODES",
        )
        println(header)
        println("-".repeat(header.length + 10))
        rows.forEach { row ->
            val actual = row.audit?.action?.name ?: "TIMEOUT"
            val ok = if (row.audit?.action == row.preset.expectedDecision) "PASS" else "FAIL"
            println(
                "%-22s | %-8s | %-8s | %5s | %-6s | %s".format(
                    row.preset.id.name,
                    row.preset.expectedDecision.name,
                    actual,
                    row.audit?.riskScore?.toString() ?: "-",
                    ok,
                    row.audit?.reasonCodes?.ifBlank { "-" } ?: "-",
                ),
            )
        }
        println()
    }
}
