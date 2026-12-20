package com.fintech.fraud.api

import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.service.AuditHistoryView
import com.fintech.fraud.service.DashboardSummary
import com.fintech.fraud.service.ManualReviewService
import com.fintech.fraud.service.TransactionView
import jakarta.persistence.OptimisticLockException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.security.Principal
import java.util.UUID

data class ReviewRequest(
    val reviewer: String? = null,
    val note: String? = null,
)

data class MeResponse(
    val username: String,
    val roles: List<String>,
)

/** Ops dashboard API (requires ROLE_OPS_ADMIN): summary KPIs, transaction list, audit history, manual approve/reject. */
@RestController
@RequestMapping("/api/admin")
class AdminDashboardController(
    private val reviewService: ManualReviewService,
    private val pipelineMetrics: PipelineMetrics? = null,
) {

    @GetMapping("/me")
    fun me(authentication: Authentication): MeResponse = MeResponse(
        username = authentication.name,
        roles = authentication.authorities.map { it.authority },
    )

    @GetMapping("/summary")
    fun summary(): DashboardSummary {
        val summary = reviewService.summary()
        return pipelineMetrics?.let { summary.copy(latency = it.latencySnapshot()) } ?: summary
    }

    @GetMapping("/transactions")
    fun transactions(
        @RequestParam(required = false) filter: String?,
        @RequestParam(required = false) query: String?,
        @RequestParam(required = false) limit: Int?,
    ): List<TransactionView> = reviewService.transactions(filter, query, limit)

    @GetMapping("/transactions/{paymentId}/history")
    fun history(@PathVariable paymentId: UUID): List<AuditHistoryView> = reviewService.history(paymentId)

    @PostMapping("/transactions/{paymentId}/approve")
    fun approve(
        @PathVariable paymentId: UUID,
        @RequestBody(required = false) request: ReviewRequest?,
        principal: Principal?,
    ): TransactionView = reviewService.approve(paymentId, reviewer(principal, request), request?.note)

    @PostMapping("/transactions/{paymentId}/reject")
    fun reject(
        @PathVariable paymentId: UUID,
        @RequestBody(required = false) request: ReviewRequest?,
        principal: Principal?,
    ): TransactionView = reviewService.reject(paymentId, reviewer(principal, request), request?.note)

    /** Handles JPA @Version conflicts raised on transaction commit outside ManualReviewService.review(). */
    @ExceptionHandler(ObjectOptimisticLockingFailureException::class, OptimisticLockException::class)
    fun handleOptimisticLock(): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(
            mapOf("error" to "Payment was already reviewed concurrently by another analyst"),
        )

    /** The signed-in ops user always wins over any reviewer name supplied in the request body. */
    private fun reviewer(principal: Principal?, request: ReviewRequest?): String? =
        principal?.name ?: request?.reviewer
}
