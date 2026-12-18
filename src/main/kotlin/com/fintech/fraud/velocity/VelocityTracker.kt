package com.fintech.fraud.velocity

import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.VelocitySnapshot

/**
 * Live per-customer sliding-window velocity. Every incoming payment is recorded and the snapshot
 * returned covers all of the customer's payments in the configured window (including this one).
 */
interface VelocityTracker {
    fun recordAndSnapshot(payment: Payment): VelocitySnapshot
}
