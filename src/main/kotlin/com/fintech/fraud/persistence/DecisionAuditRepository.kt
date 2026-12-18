package com.fintech.fraud.persistence

import com.fintech.fraud.domain.DecisionAction
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
interface DecisionAuditRepository : JpaRepository<DecisionAuditEntity, Long> {
    fun findByPaymentId(paymentId: UUID): List<DecisionAuditEntity>

    fun existsByPaymentId(paymentId: UUID): Boolean

    fun findTop200ByOrderByDecidedAtDesc(): List<DecisionAuditEntity>

    fun findAllByOrderByDecidedAtDesc(pageable: Pageable): List<DecisionAuditEntity>

    fun countByAction(action: DecisionAction): Long

    fun countByReviewStatus(reviewStatus: String): Long

    @Query("select avg(d.riskScore) from DecisionAuditEntity d")
    fun averageRiskScore(): Double?

    @Query("select avg(d.latencyMs) from DecisionAuditEntity d")
    fun averageLatencyMs(): Double?
}
