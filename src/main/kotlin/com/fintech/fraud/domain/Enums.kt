package com.fintech.fraud.domain

/** Final outcome of the decisioning pipeline for a payment. */
enum class DecisionAction {
    /** Release the payment to clearing. */
    APPROVE,

    /** Challenge the payer (e.g. in-app confirmation / step-up authentication) before release. */
    STEP_UP,

    /** Park the payment for manual fraud / AML review. Costly on instant rails because of the 10s SLA. */
    HOLD,

    /** Decline the payment outright (e.g. sanctions hard stop). */
    REJECT,
}

/** Payment scheme the instruction is sent over. */
enum class PaymentRail {
    SEPA_INSTANT,
    SEPA_CREDIT_TRANSFER,
    UK_FASTER_PAYMENTS,
    SWIFT,
    INTERNAL_BOOK_TRANSFER,
}

/** KYC-derived risk classification of the customer. */
enum class CustomerRiskTier {
    LOW,
    MEDIUM,
    HIGH,
    PEP, // Politically Exposed Person
}

/** Grouping of fraud / AML rules. */
enum class RuleCategory {
    PAYEE,
    AMOUNT,
    VELOCITY,
    SANCTIONS,
    AML,
    DEVICE,
}

/** Machine-readable explanation attached to a decision (audit, case management, customer messaging). */
enum class ReasonCode(val description: String) {
    NEW_PAYEE("Payee has not been paid by this customer before"),
    VOP_NO_MATCH("Verification of Payee returned no match"),
    AMOUNT_ANOMALY("Amount deviates significantly from the customer's baseline"),
    VELOCITY_COUNT_BREACH("Too many payments in the velocity window"),
    VELOCITY_AMOUNT_BREACH("Cumulative amount in the velocity window exceeds the limit"),
    SANCTIONS_MATCH("Beneficiary name or account matches a sanctions list entry"),
    MULE_ACCOUNT_PATTERN("Beneficiary account shows mule behaviour (many unrelated inbound credits, rapid onward transfers)"),
    HIGH_RISK_CUSTOMER("Customer is classified as high risk or PEP"),
    RULE_EVALUATION_ERROR("A rule failed to evaluate; decision degraded to fail-safe"),
}
