package com.fintech.fraud.velocity

import com.fintech.fraud.domain.Payment

/**
 * Tracks receiver fan-in: how many distinct senders have paid a given beneficiary IBAN within
 * the configured sliding window. Used for real-time money-mule detection.
 */
interface PayeeFanInTracker {
    /**
     * Records [payment] (sender -> beneficiary IBAN) and returns the live count of distinct
     * senders who paid that beneficiary IBAN within the sliding window.
     * Returns 0 when the beneficiary IBAN is blank or "UNKNOWN".
     */
    fun recordAndCountDistinctSenders(payment: Payment): Int
}
