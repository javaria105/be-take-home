package com.ender.takehome.stripe

import java.math.BigDecimal
import java.time.Instant

enum class CardPaymentStatus {
    INITIATED, PROCESSING, SUCCEEDED, FAILED, REFUNDED, PARTIALLY_REFUNDED
}

data class SavedCard(
    val id: Long = 0,
    val tenantId: Long,
    val stripePaymentMethodId: String,
    val cardBrand: String,
    val lastFour: String,
    val expMonth: Int,
    val expYear: Int,
    val isDefault: Boolean = false,
    val createdAt: Instant = Instant.now(),
)

data class CardPayment(
    val id: Long = 0,
    val rentChargeId: Long,
    val savedCardId: Long,
    val amount: BigDecimal,
    val status: CardPaymentStatus,
    val stripePaymentIntentId: String? = null,
    val stripeChargeId: String? = null,
    val stripeRefundId: String? = null,
    val failureCode: String? = null,
    val failureMessage: String? = null,
    val createdAt: Instant = Instant.now(),
)
