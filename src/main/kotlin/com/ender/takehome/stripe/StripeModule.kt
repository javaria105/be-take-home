package com.ender.takehome.stripe

import com.ender.takehome.config.StripeClient
import com.ender.takehome.config.TransactionHelper
import com.ender.takehome.exception.ResourceNotFoundException
import com.ender.takehome.config.UserPrincipal
import com.ender.takehome.generated.tables.Leases.LEASES
import com.ender.takehome.generated.tables.RentCharges.RENT_CHARGES
import com.ender.takehome.ledger.LedgerModule
import com.ender.takehome.model.RentChargeStatus
import com.ender.takehome.tenant.TenantModule
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

@Service
class StripeModule(
    private val dataAccess: StripeDataAccess,
    private val stripeClient: StripeClient,
    private val transactionHelper: TransactionHelper,
    private val dsl: DSLContext,
) {

    private val log = LoggerFactory.getLogger(StripeModule::class.java)

    // --- Customer ---

    fun getOrCreateStripeCustomerId(tenantId: Long, email: String, name: String): String {
        val existing = dataAccess.findStripeCustomerIdByTenantId(tenantId)
        if (existing != null) return existing
        val customerId = stripeClient.createCustomer(email, name)
        dataAccess.updateStripeCustomerId(tenantId, customerId)
        log.info("Created Stripe customer customerId={} tenantId={}", customerId, tenantId)
        return customerId
    }

    // --- Card management ---

    fun createSetupIntent(tenantId: Long, email: String, name: String): String {
        val customerId = getOrCreateStripeCustomerId(tenantId, email, name)
        return stripeClient.createSetupIntent(customerId)
    }

    fun addCard(tenantId: Long, stripePaymentMethodId: String): SavedCard {
        val details = stripeClient.retrievePaymentMethod(stripePaymentMethodId)
        val isFirst = dataAccess.countCardsByTenantId(tenantId) == 0
        if (isFirst) {
            dataAccess.clearDefaultCards(tenantId)
        }
        return dataAccess.saveSavedCard(
            SavedCard(
                tenantId = tenantId,
                stripePaymentMethodId = details.stripePaymentMethodId,
                cardBrand = details.brand,
                lastFour = details.lastFour,
                expMonth = details.expMonth,
                expYear = details.expYear,
                isDefault = isFirst,
            )
        )
    }

    fun listCards(tenantId: Long, startAfterId: Long?, limit: Int): List<SavedCard> {
        val sanitized = limit.coerceIn(1, 100)
        return dataAccess.findSavedCardsByTenantIdCursor(tenantId, startAfterId, sanitized + 1)
            .take(sanitized)
    }

    fun deleteCard(tenantId: Long, cardId: Long) {
        val card = dataAccess.findSavedCardById(cardId)
            ?: throw ResourceNotFoundException("Card not found: $cardId")
        if (card.tenantId != tenantId) {
            throw ResourceNotFoundException("Card not found: $cardId")
        }
        stripeClient.detachPaymentMethod(card.stripePaymentMethodId)
        dataAccess.deleteSavedCard(cardId)
    }

    // --- Payment initiation ---

    fun initiatePayment(tenantId: Long, rentChargeId: Long, savedCardId: Long): CardPayment {
        // Validate rent charge belongs to this tenant
        val charge = findChargeForTenant(rentChargeId, tenantId)

        // Check charge is not already paid
        if (charge.status == RentChargeStatus.PAID) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Rent charge $rentChargeId is already paid")
        }

        // Check no duplicate in-flight payment
        dataAccess.findActiveCardPaymentForCharge(rentChargeId)?.let {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Payment already in progress for charge $rentChargeId")
        }

        // Validate card belongs to this tenant
        val card = dataAccess.findSavedCardById(savedCardId)
            ?: throw ResourceNotFoundException("Card not found: $savedCardId")
        if (card.tenantId != tenantId) {
            throw ResourceNotFoundException("Card not found: $savedCardId")
        }

        // Get Stripe customer ID
        val stripeCustomerId = dataAccess.findStripeCustomerIdByTenantId(tenantId)
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Tenant has no Stripe customer — add a card first")

        // Insert INITIATED before calling Stripe — guarantees a local record even if Stripe call fails
        var payment = dataAccess.insertCardPayment(
            CardPayment(
                rentChargeId = rentChargeId,
                savedCardId = savedCardId,
                amount = charge.amount,
                status = CardPaymentStatus.INITIATED,
            )
        )

        // Call Stripe — must catch all exceptions and transition to FAILED
        return try {
            val amountCents = charge.amount.multiply(BigDecimal(100)).toLong()
            val idempotencyKey = "pay-${rentChargeId}-${tenantId}"
            val result = stripeClient.createPaymentIntent(
                customerId = stripeCustomerId,
                paymentMethodId = card.stripePaymentMethodId,
                amountCents = amountCents,
                idempotencyKey = idempotencyKey,
            )
            payment = dataAccess.updateCardPayment(
                payment.copy(
                    status = CardPaymentStatus.PROCESSING,
                    stripePaymentIntentId = result.paymentIntentId,
                    stripeChargeId = result.chargeId,
                )
            )
            log.info("Payment initiated paymentId={} rentChargeId={} tenantId={}", payment.id, rentChargeId, tenantId)
            payment
        } catch (e: Exception) {
            // Never leave a row stranded in INITIATED
            log.error("Stripe call failed for paymentId={} rentChargeId={}: {}", payment.id, rentChargeId, e.message)
            dataAccess.updateCardPayment(payment.copy(status = CardPaymentStatus.FAILED))
            throw e
        }
    }

    fun getCardPayment(tenantId: Long, paymentId: Long): CardPayment {
        val payment = dataAccess.findCardPaymentById(paymentId)
            ?: throw ResourceNotFoundException("Payment not found: $paymentId")
        // Verify ownership via rent charge
        findChargeForTenant(payment.rentChargeId, tenantId)
        return payment
    }

    fun getCardPaymentsByRentCharge(rentChargeId: Long, tenantId: Long, startAfterId: Long?, limit: Int): List<CardPayment> {
        findChargeForTenant(rentChargeId, tenantId)
        val sanitized = limit.coerceIn(1, 100)
        return dataAccess.findCardPaymentsByRentChargeIdCursor(rentChargeId, startAfterId, sanitized + 1)
            .take(sanitized)
    }

    // --- Webhook lifecycle ---

    fun webhookAlreadyProcessed(eventId: String): Boolean =
        dataAccess.webhookEventExists(eventId)

    fun recordWebhookProcessed(eventId: String, eventType: String) =
        dataAccess.insertWebhookEvent(eventId, eventType)

    fun handlePaymentSucceeded(paymentIntentId: String, chargeId: String?) {
        val payment = dataAccess.findCardPaymentByStripePaymentIntentId(paymentIntentId)
            ?: run {
                log.warn("payment_intent.succeeded — no payment found for paymentIntentId={}", paymentIntentId)
                return
            }
        if (payment.status == CardPaymentStatus.SUCCEEDED) return // already settled
        transactionHelper.executeWithRetry {
            dataAccess.updateCardPayment(
                payment.copy(
                    status = CardPaymentStatus.SUCCEEDED,
                    stripeChargeId = chargeId ?: payment.stripeChargeId,
                )
            )
            updateRentChargeStatus(payment.rentChargeId, RentChargeStatus.PAID)
        }
        log.info("Payment succeeded paymentId={} rentChargeId={}", payment.id, payment.rentChargeId)
    }

    fun handlePaymentFailed(paymentIntentId: String, failureCode: String?, failureMessage: String?) {
        val payment = dataAccess.findCardPaymentByStripePaymentIntentId(paymentIntentId)
            ?: run {
                log.warn("payment_intent.payment_failed — no payment found for paymentIntentId={}", paymentIntentId)
                return
            }
        if (payment.status == CardPaymentStatus.FAILED) return
        dataAccess.updateCardPayment(
            payment.copy(
                status = CardPaymentStatus.FAILED,
                failureCode = failureCode,
                failureMessage = failureMessage,
            )
        )
        log.info("Payment failed paymentId={} code={}", payment.id, failureCode)
    }

    fun handlePaymentCanceled(paymentIntentId: String) {
        val payment = dataAccess.findCardPaymentByStripePaymentIntentId(paymentIntentId)
            ?: run {
                log.warn("payment_intent.canceled — no payment found for paymentIntentId={}", paymentIntentId)
                return
            }
        if (payment.status == CardPaymentStatus.FAILED) return
        dataAccess.updateCardPayment(payment.copy(status = CardPaymentStatus.FAILED))
    }

    fun handleRefund(chargeId: String, isFullRefund: Boolean) {
        val payment = dataAccess.findCardPaymentByStripeChargeId(chargeId)
            ?: run {
                log.warn("charge.refunded — no payment found for chargeId={}", chargeId)
                return
            }
        if (payment.status == CardPaymentStatus.REFUNDED) return
        val newStatus = if (isFullRefund) CardPaymentStatus.REFUNDED else CardPaymentStatus.PARTIALLY_REFUNDED
        transactionHelper.executeWithRetry {
            dataAccess.updateCardPayment(payment.copy(status = newStatus))
            if (isFullRefund) {
                updateRentChargeStatus(payment.rentChargeId, RentChargeStatus.PENDING)
            }
        }
        log.info("Payment refunded paymentId={} full={}", payment.id, isFullRefund)
    }

    // --- Refund ---

    fun refundPayment(paymentId: Long): CardPayment {
        val payment = dataAccess.findCardPaymentById(paymentId)
            ?: throw ResourceNotFoundException("Payment not found: $paymentId")
        if (payment.status != CardPaymentStatus.SUCCEEDED) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Only succeeded payments can be refunded")
        }
        val refundId = stripeClient.createRefund(payment.stripePaymentIntentId!!)
        return dataAccess.updateCardPayment(payment.copy(stripeRefundId = refundId))
    }

    // --- Helpers ---

    private fun findChargeForTenant(rentChargeId: Long, tenantId: Long) =
        dsl.select(
            RENT_CHARGES.ID,
            RENT_CHARGES.LEASE_ID,
            RENT_CHARGES.AMOUNT,
            RENT_CHARGES.STATUS,
            RENT_CHARGES.DUE_DATE,
            RENT_CHARGES.CREATED_AT,
        )
            .from(RENT_CHARGES)
            .join(LEASES).on(LEASES.ID.eq(RENT_CHARGES.LEASE_ID))
            .where(RENT_CHARGES.ID.eq(rentChargeId))
            .and(LEASES.TENANT_ID.eq(tenantId))
            .fetchOne()
            ?.let {
                com.ender.takehome.model.RentCharge(
                    id = it[RENT_CHARGES.ID]!!,
                    leaseId = it[RENT_CHARGES.LEASE_ID]!!,
                    amount = it[RENT_CHARGES.AMOUNT]!!,
                    status = RentChargeStatus.valueOf(it[RENT_CHARGES.STATUS]!!),
                    dueDate = it[RENT_CHARGES.DUE_DATE]!!,
                    createdAt = it[RENT_CHARGES.CREATED_AT]!!.toInstant(java.time.ZoneOffset.UTC),
                )
            }
            ?: throw ResourceNotFoundException("Rent charge not found: $rentChargeId")

    private fun updateRentChargeStatus(rentChargeId: Long, status: RentChargeStatus) {
        dsl.update(RENT_CHARGES)
            .set(RENT_CHARGES.STATUS, status.name)
            .where(RENT_CHARGES.ID.eq(rentChargeId))
            .execute()
    }
}
