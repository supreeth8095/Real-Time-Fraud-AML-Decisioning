package com.fintech.fraud.outbox

import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant

interface OutboxEventRepository : JpaRepository<OutboxEventEntity, Long> {

    /** PENDING events whose retry time has arrived, oldest first, limited by [pageable]. */
    @Query(
        "select e from OutboxEventEntity e " +
            "where e.status = com.fintech.fraud.outbox.OutboxStatus.PENDING and e.nextAttemptAt <= :now " +
            "order by e.createdAt asc, e.id asc",
    )
    fun findDueEvents(@Param("now") now: Instant, pageable: Pageable): List<OutboxEventEntity>

    fun countByStatus(status: OutboxStatus): Long
}
