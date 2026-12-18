package com.fintech.fraud.api

import com.fintech.fraud.demo.ScenarioPreset
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.iso20022.Iso20022Pacs008Parser
import com.fintech.fraud.iso20022.Iso20022ParseException
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.persistence.DecisionAuditRepository
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class PaymentRequest(
    val senderCustomerId: String? = null,
    val amount: BigDecimal? = null,
    val currency: String? = "EUR",
    val payeeName: String? = null,
    val payeeAccount: String? = null,
    val note: String? = null,
)

data class PaymentAccepted(
    val paymentId: UUID,
    val status: String,
    val submittedAt: Instant,
)

/** 202 body for POST /api/payments/iso20022: same core fields as [PaymentAccepted] plus what was parsed. */
data class Iso20022PaymentAccepted(
    val paymentId: UUID,
    val status: String,
    val submittedAt: Instant,
    val messageType: String,
    val endToEndId: String,
    val debtorCustomerId: String,
    val creditorName: String,
    val creditorIban: String,
    val amount: BigDecimal,
    val currency: String,
    val rail: String,
    val initiatedAt: Instant,
)

data class ApiError(
    val status: Int,
    val error: String,
    val message: String,
    val path: String? = null,
    val timestamp: Instant = Instant.now(),
)

data class DecisionResponse(
    val paymentId: UUID,
    val status: String, // PENDING or DECIDED
    val decision: String? = null,
    val riskScore: Int? = null,
    val reasonCodes: List<String> = emptyList(),
    val latencyMs: Long? = null,
    val decidedAt: Instant? = null,
    val reviewStatus: String? = null,
    val originalDecision: String? = null,
)

/** Minimal REST API used by the web demo UI. */
@RestController
@RequestMapping("/api")
class PaymentController(
    private val producer: PaymentEventProducer,
    private val generator: SyntheticDataGenerator,
    private val auditRepository: DecisionAuditRepository,
    private val pacs008Parser: Iso20022Pacs008Parser,
) {

    @PostMapping("/payments")
    fun submit(@RequestBody request: PaymentRequest): ResponseEntity<PaymentAccepted> {
        val sender = request.senderCustomerId?.trim().orEmpty()
        val payeeName = request.payeeName?.trim().orEmpty()
        val payeeAccount = request.payeeAccount?.trim().orEmpty()
        val amount = request.amount
        if (sender.isEmpty() || payeeName.isEmpty() || payeeAccount.isEmpty()) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "senderCustomerId, payeeName and payeeAccount are required")
        }
        if (amount == null || amount <= BigDecimal.ZERO) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "amount must be greater than zero")
        }

        val payment = generator.toPayment(sender, amount, request.currency, payeeName, payeeAccount, request.note)
        producer.publishRaw(payment)
        return ResponseEntity.accepted().body(PaymentAccepted(payment.paymentId, "PENDING", Instant.now()))
    }

    /** ISO 20022 pacs.008 (FIToFICustomerCreditTransfer) ingestion, e.g. a SEPA Instant message from TIPS / RT1. */
    @PostMapping(
        "/payments/iso20022",
        consumes = [MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_XML_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    fun submitIso20022(@RequestBody xml: String): ResponseEntity<Iso20022PaymentAccepted> {
        val payment = pacs008Parser.parse(xml)
        producer.publishRaw(payment)
        return ResponseEntity.accepted().body(
            Iso20022PaymentAccepted(
                paymentId = payment.paymentId,
                status = "PENDING",
                submittedAt = Instant.now(),
                messageType = "pacs.008",
                endToEndId = payment.endToEndId,
                debtorCustomerId = payment.debtorCustomerId,
                creditorName = payment.creditorName,
                creditorIban = payment.creditorIban,
                amount = payment.amount,
                currency = payment.currency,
                rail = payment.rail.name,
                initiatedAt = payment.initiatedAt,
            ),
        )
    }

    @ExceptionHandler(Iso20022ParseException::class)
    fun onIso20022Error(e: Iso20022ParseException): ResponseEntity<ApiError> =
        ResponseEntity.badRequest()
            .contentType(MediaType.APPLICATION_JSON)
            .body(ApiError(400, "Bad Request", e.message ?: "Invalid pacs.008 message", "/api/payments/iso20022"))

    @GetMapping("/payments/{paymentId}/decision")
    fun decision(@PathVariable paymentId: UUID): DecisionResponse {
        val audit = auditRepository.findByPaymentId(paymentId).firstOrNull()
            ?: return DecisionResponse(paymentId = paymentId, status = "PENDING")
        return DecisionResponse(
            paymentId = paymentId,
            status = "DECIDED",
            decision = audit.action.name,
            riskScore = audit.riskScore,
            reasonCodes = audit.reasonCodes?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
            latencyMs = audit.latencyMs,
            decidedAt = audit.decidedAt,
            reviewStatus = audit.effectiveReviewStatus,
            originalDecision = audit.originalAction?.name,
        )
    }

    @GetMapping("/demo/scenarios")
    fun scenarios(): List<ScenarioPreset> = generator.scenarios
}
