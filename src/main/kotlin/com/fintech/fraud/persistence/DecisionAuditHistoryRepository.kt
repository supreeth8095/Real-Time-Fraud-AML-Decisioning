package com.fintech.fraud.persistence

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
interface DecisionAuditHistoryRepository : JpaRepository<DecisionAuditHistoryEntity, Long> {
    fun findByPaymentIdOrderByRecordedAtAscIdAsc(paymentId: UUID): List<DecisionAuditHistoryEntity>
}
