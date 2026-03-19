package com.ender.takehome.stripe

import com.ender.takehome.config.StripeConfig
import com.ender.takehome.config.UserPrincipal
import com.ender.takehome.dto.response.CursorPage
import com.ender.takehome.tenant.TenantModule
import com.stripe.exception.SignatureVerificationException
import com.stripe.net.Webhook
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.*

// --- Request DTOs ---

data class SetupIntentResponse(val clientSecret: String)

data class AddCardRequest(
    @field:NotBlank val stripePaymentMethodId: String,
)

data class SavedCardResponse(
    val id: Long,
    val brand: String,
    val lastFour: String,
    val expMonth: Int,
    val expYear: Int,
    val isDefault: Boolean,
) {
    companion object {
        fun from(card: SavedCard) = SavedCardResponse(
            id = card.id,
            brand = card.cardBrand,
            lastFour = card.lastFour,
            expMonth = card.expMonth,
            expYear = card.expYear,
            isDefault = card.isDefault,
        )
    }
}

data class InitiatePaymentRequest(
    @field:NotNull val rentChargeId: Long,
    @field:NotNull val savedCardId: Long,
)

data class CardPaymentResponse(
    val id: Long,
    val rentChargeId: Long,
    val amount: java.math.BigDecimal,
    val status: CardPaymentStatus,
    val cardBrand: String?,
    val lastFour: String?,
    val stripePaymentIntentId: String?,
    val failureCode: String?,
    val failureMessage: String?,
    val createdAt: java.time.Instant,
) {
    companion object {
        fun from(payment: CardPayment, card: SavedCard?) = CardPaymentResponse(
            id = payment.id,
            rentChargeId = payment.rentChargeId,
            amount = payment.amount,
            status = payment.status,
            cardBrand = card?.cardBrand,
            lastFour = card?.lastFour,
            stripePaymentIntentId = payment.stripePaymentIntentId,
            failureCode = payment.failureCode,
            failureMessage = payment.failureMessage,
            createdAt = payment.createdAt,
        )
    }
}

data class RefundResponse(
    val id: Long,
    val status: CardPaymentStatus,
    val stripeRefundId: String?,
)

// --- Controller ---

@RestController
class StripeApi(
    private val stripeModule: StripeModule,
    private val stripeConfig: StripeConfig,
    private val dataAccess: StripeDataAccess,
    private val tenantModule: TenantModule,
) {

    private val log = LoggerFactory.getLogger(StripeApi::class.java)

    // --- Card management ---

    @PostMapping("/api/cards/setup")
    @PreAuthorize("hasRole('TENANT')")
    fun createSetupIntent(): SetupIntentResponse {
        val principal = UserPrincipal.current()
        val tenantId = principal.tenantId!!
        val tenant = tenantModule.getById(tenantId)
        val fullName = "${tenant.firstName} ${tenant.lastName}"
        val clientSecret = stripeModule.createSetupIntent(tenantId, principal.email, fullName)
        return SetupIntentResponse(clientSecret)
    }

    @PostMapping("/api/cards")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('TENANT')")
    fun addCard(@Valid @RequestBody request: AddCardRequest): SavedCardResponse {
        val tenantId = UserPrincipal.current().tenantId!!
        return SavedCardResponse.from(stripeModule.addCard(tenantId, request.stripePaymentMethodId))
    }

    @GetMapping("/api/cards")
    @PreAuthorize("hasRole('TENANT')")
    fun listCards(
        @RequestParam(required = false) startAfterId: Long?,
        @RequestParam(defaultValue = "20") limit: Int,
    ): CursorPage<SavedCardResponse> {
        val tenantId = UserPrincipal.current().tenantId!!
        val items = stripeModule.listCards(tenantId, startAfterId, limit)
        val hasMore = items.size > limit.coerceIn(1, 100)
        return CursorPage(items.take(limit.coerceIn(1, 100)).map { SavedCardResponse.from(it) }, hasMore)
    }

    @DeleteMapping("/api/cards/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('TENANT')")
    fun deleteCard(@PathVariable id: Long) {
        val tenantId = UserPrincipal.current().tenantId!!
        stripeModule.deleteCard(tenantId, id)
    }

    // --- Payments ---

    @PostMapping("/api/credit-card-payments")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasRole('TENANT')")
    fun initiatePayment(@Valid @RequestBody request: InitiatePaymentRequest): CardPaymentResponse {
        val tenantId = UserPrincipal.current().tenantId!!
        val payment = stripeModule.initiatePayment(tenantId, request.rentChargeId, request.savedCardId)
        val card = dataAccess.findSavedCardById(payment.savedCardId)
        return CardPaymentResponse.from(payment, card)
    }

    @GetMapping("/api/credit-card-payments/{id}")
    @PreAuthorize("hasRole('TENANT')")
    fun getPayment(@PathVariable id: Long): CardPaymentResponse {
        val tenantId = UserPrincipal.current().tenantId!!
        val payment = stripeModule.getCardPayment(tenantId, id)
        val card = dataAccess.findSavedCardById(payment.savedCardId)
        return CardPaymentResponse.from(payment, card)
    }

    @GetMapping("/api/credit-card-payments", params = ["rentChargeId"])
    @PreAuthorize("hasRole('TENANT')")
    fun getPaymentsByRentCharge(
        @RequestParam rentChargeId: Long,
        @RequestParam(required = false) startAfterId: Long?,
        @RequestParam(defaultValue = "20") limit: Int,
    ): CursorPage<CardPaymentResponse> {
        val tenantId = UserPrincipal.current().tenantId!!
        val items = stripeModule.getCardPaymentsByRentCharge(rentChargeId, tenantId, startAfterId, limit)
        val sanitized = limit.coerceIn(1, 100)
        val hasMore = items.size > sanitized
        return CursorPage(
            items.take(sanitized).map { CardPaymentResponse.from(it, dataAccess.findSavedCardById(it.savedCardId)) },
            hasMore,
        )
    }

    // --- Refund (PM only) ---

    @PostMapping("/api/credit-card-payments/{id}/refund")
    @PreAuthorize("hasRole('PROPERTY_MANAGER')")
    fun refundPayment(@PathVariable id: Long): RefundResponse {
        val payment = stripeModule.refundPayment(id)
        return RefundResponse(
            id = payment.id,
            status = payment.status,
            stripeRefundId = payment.stripeRefundId,
        )
    }

    // --- Webhook ---

    @PostMapping("/api/stripe/webhook")
    fun handleWebhook(
        @RequestBody payload: String,
        @RequestHeader("Stripe-Signature") signature: String,
    ): ResponseEntity<Unit> {
        val event = try {
            Webhook.constructEvent(payload, signature, stripeConfig.webhookSecret)
        } catch (e: SignatureVerificationException) {
            return ResponseEntity.badRequest().build()
        }

        if (stripeModule.webhookAlreadyProcessed(event.id)) {
            return ResponseEntity.ok().build()
        }

        when (event.type) {
            "payment_intent.succeeded" -> {
                val pi = event.dataObjectDeserializer.getObject()
                    .orElse(null) as? com.stripe.model.PaymentIntent ?: return ResponseEntity.ok().build()
                stripeModule.handlePaymentSucceeded(pi.id, pi.latestCharge)
            }
            "payment_intent.payment_failed" -> {
                val pi = event.dataObjectDeserializer.getObject()
                    .orElse(null) as? com.stripe.model.PaymentIntent ?: return ResponseEntity.ok().build()
                stripeModule.handlePaymentFailed(
                    pi.id,
                    pi.lastPaymentError?.code,
                    pi.lastPaymentError?.message,
                )
            }
            "payment_intent.canceled" -> {
                val pi = event.dataObjectDeserializer.getObject()
                    .orElse(null) as? com.stripe.model.PaymentIntent ?: return ResponseEntity.ok().build()
                stripeModule.handlePaymentCanceled(pi.id)
            }
            "charge.refunded" -> {
                val charge = event.dataObjectDeserializer.getObject()
                    .orElse(null) as? com.stripe.model.Charge ?: return ResponseEntity.ok().build()
                val isFullRefund = charge.amountRefunded == charge.amount
                stripeModule.handleRefund(charge.id, isFullRefund)
            }
            // Unknown events are silently ignored — always return 200 so Stripe stops retrying
        }

        try {
            stripeModule.recordWebhookProcessed(event.id, event.type)
        } catch (e: Exception) {
            // Duplicate webhook — UNIQUE constraint means already processed, safe to ignore
            log.warn("Webhook event already recorded, likely duplicate: eventId={}", event.id)
        }
        return ResponseEntity.ok().build()
    }
}