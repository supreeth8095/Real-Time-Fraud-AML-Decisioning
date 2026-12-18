package com.fintech.fraud.demo

import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.seed.SeedData
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

enum class DemoScenarioId { NORMAL_APPROVE, NEW_PAYEE_STEP_UP, MULE_PATTERN_HOLD, SANCTIONS_REJECT }

/** A demo scenario: metadata plus the form values used by the runner and the web UI quick-fill buttons. */
data class ScenarioPreset(
    val id: DemoScenarioId,
    val label: String,
    val description: String,
    val expectedDecision: DecisionAction,
    val senderCustomerId: String,
    val amount: BigDecimal,
    val currency: String,
    val payeeName: String,
    val payeeAccount: String,
    val note: String?,
)

/** Builds synthetic [Payment] events and scenario presets for demos and tests. */
@Component
class SyntheticDataGenerator(private val seedData: SeedData) {

    val scenarios: List<ScenarioPreset> = listOf(
        ScenarioPreset(
            id = DemoScenarioId.NORMAL_APPROVE,
            label = "Normal",
            description = "Regular customer pays a known payee a typical amount.",
            expectedDecision = DecisionAction.APPROVE,
            senderCustomerId = "CUST-1001",
            amount = BigDecimal("240.00"),
            currency = "EUR",
            payeeName = "Woningbouw Rent BV",
            payeeAccount = "NL02 ABNA 0123 4567 89",
            note = "Monthly rent",
        ),
        ScenarioPreset(
            id = DemoScenarioId.NEW_PAYEE_STEP_UP,
            label = "New Payee Step-Up",
            description = "First payment to a new payee, about 4x the customer's usual amount (possible APP scam).",
            expectedDecision = DecisionAction.STEP_UP,
            senderCustomerId = "CUST-1001",
            amount = BigDecimal("1000.00"),
            currency = "EUR",
            payeeName = "Secure Account Services",
            payeeAccount = "DE89 3704 0044 0532 0130 00",
            note = "Urgent: move funds to safe account",
        ),
        ScenarioPreset(
            id = DemoScenarioId.MULE_PATTERN_HOLD,
            label = "Mule Pattern",
            description = "Payment to an account that received many large credits from unrelated senders " +
                "in the last few hours and forwarded almost all of it onward.",
            expectedDecision = DecisionAction.HOLD,
            senderCustomerId = "CUST-1002",
            amount = BigDecimal("1300.00"),
            currency = "EUR",
            payeeName = "Fast Logistics UAB",
            payeeAccount = "LT12 1000 0111 0100 1000",
            note = "Consulting fee",
        ),
        ScenarioPreset(
            id = DemoScenarioId.SANCTIONS_REJECT,
            label = "Sanctions Hit",
            description = "Payee name is a close (fuzzy) match of a stub sanctions list entry.",
            expectedDecision = DecisionAction.REJECT,
            senderCustomerId = "CUST-1001",
            amount = BigDecimal("300.00"),
            currency = "EUR",
            payeeName = "Viktor Petrov Exports",
            payeeAccount = "DE02 1203 0000 0000 2020 51",
            note = "Goods payment",
        ),
    )

    fun preset(id: DemoScenarioId): ScenarioPreset = scenarios.first { it.id == id }

    fun paymentFor(id: DemoScenarioId): Payment = toPayment(preset(id))

    fun allScenarioPayments(): List<Pair<ScenarioPreset, Payment>> = scenarios.map { it to toPayment(it) }

    /** Builds a payment from UI / API form values. */
    fun toPayment(
        senderCustomerId: String,
        amount: BigDecimal,
        currency: String?,
        payeeName: String,
        payeeAccount: String,
        note: String?,
    ): Payment {
        val debtorIban = seedData.findCustomer(senderCustomerId)?.iban ?: "UNKNOWN"
        return Payment(
            paymentId = UUID.randomUUID(),
            endToEndId = "E2E-" + UUID.randomUUID().toString().take(12).uppercase(),
            debtorCustomerId = senderCustomerId.trim(),
            debtorIban = debtorIban,
            creditorName = payeeName.trim(),
            creditorIban = SeedData.normaliseIban(payeeAccount),
            amount = amount,
            currency = currency?.trim()?.uppercase()?.ifEmpty { null } ?: "EUR",
            remittanceInfo = note?.trim()?.ifEmpty { null },
            channel = "DEMO",
        )
    }

    private fun toPayment(p: ScenarioPreset): Payment =
        toPayment(p.senderCustomerId, p.amount, p.currency, p.payeeName, p.payeeAccount, p.note)
}
