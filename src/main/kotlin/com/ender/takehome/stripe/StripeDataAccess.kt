package com.ender.takehome.stripe

import com.ender.takehome.generated.tables.Leases.LEASES
import com.ender.takehome.generated.tables.Payments.PAYMENTS
import com.ender.takehome.generated.tables.RentCharges.RENT_CHARGES
import com.ender.takehome.generated.tables.SavedCards.SAVED_CARDS
import com.ender.takehome.generated.tables.StripeWebhookEvents.STRIPE_WEBHOOK_EVENTS
import com.ender.takehome.generated.tables.Tenants.TENANTS
import com.ender.takehome.generated.tables.records.PaymentsRecord
import com.ender.takehome.generated.tables.records.SavedCardsRecord
import com.ender.takehome.model.RentCharge
import com.ender.takehome.model.RentChargeStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.ZoneOffset

@Component
class StripeDataAccess(private val dsl: DSLContext) {

    // --- Tenant stripe_customer_id ---

    fun findStripeCustomerIdByTenantId(tenantId: Long): String? =
        dsl.select(TENANTS.STRIPE_CUSTOMER_ID)
            .from(TENANTS)
            .where(TENANTS.ID.eq(tenantId))
            .fetchOne(TENANTS.STRIPE_CUSTOMER_ID)

    fun updateStripeCustomerId(tenantId: Long, stripeCustomerId: String) {
        dsl.update(TENANTS)
            .set(TENANTS.STRIPE_CUSTOMER_ID, stripeCustomerId)
            .where(TENANTS.ID.eq(tenantId))
            .execute()
    }

    // --- Saved cards ---

    fun findSavedCardsByTenantIdCursor(tenantId: Long, startAfterId: Long?, limit: Int): List<SavedCard> =
        dsl.selectFrom(SAVED_CARDS)
            .where(SAVED_CARDS.TENANT_ID.eq(tenantId))
            .and(if (startAfterId != null) SAVED_CARDS.ID.gt(startAfterId) else DSL.noCondition())
            .orderBy(SAVED_CARDS.ID)
            .limit(limit)
            .fetch()
            .map { it.toModel() }

    fun findSavedCardById(id: Long): SavedCard? =
        dsl.selectFrom(SAVED_CARDS)
            .where(SAVED_CARDS.ID.eq(id))
            .fetchOne()
            ?.toModel()

    fun saveSavedCard(card: SavedCard): SavedCard {
        if (card.id == 0L) {
            val record = dsl.newRecord(SAVED_CARDS).apply {
                tenantId = card.tenantId
                stripePaymentMethodId = card.stripePaymentMethodId
                cardBrand = card.cardBrand
                lastFour = card.lastFour
                expMonth = card.expMonth.toByte()
                expYear = card.expYear.toShort()
                isDefault = card.isDefault
            }
            record.store()
            return card.copy(id = record.id!!)
        }
        dsl.update(SAVED_CARDS)
            .set(SAVED_CARDS.IS_DEFAULT, card.isDefault)
            .where(SAVED_CARDS.ID.eq(card.id))
            .execute()
        return card
    }

    fun deleteSavedCard(id: Long) {
        dsl.deleteFrom(SAVED_CARDS)
            .where(SAVED_CARDS.ID.eq(id))
            .execute()
    }

    fun clearDefaultCards(tenantId: Long) {
        dsl.update(SAVED_CARDS)
            .set(SAVED_CARDS.IS_DEFAULT, false)
            .where(SAVED_CARDS.TENANT_ID.eq(tenantId))
            .execute()
    }

    fun countCardsByTenantId(tenantId: Long): Int =
        dsl.fetchCount(
            dsl.selectFrom(SAVED_CARDS)
                .where(SAVED_CARDS.TENANT_ID.eq(tenantId))
        )

    // --- Card payments ---

    fun findCardPaymentById(id: Long): CardPayment? =
        dsl.selectFrom(PAYMENTS)
            .where(PAYMENTS.ID.eq(id))
            .and(PAYMENTS.PROVIDER.eq("STRIPE"))
            .fetchOne()
            ?.toCardPaymentModel()

    fun findActiveCardPaymentForCharge(rentChargeId: Long): CardPayment? =
        dsl.selectFrom(PAYMENTS)
            .where(PAYMENTS.RENT_CHARGE_ID.eq(rentChargeId))
            .and(PAYMENTS.PROVIDER.eq("STRIPE"))
            .and(PAYMENTS.STATUS.`in`("INITIATED", "PROCESSING", "SUCCEEDED"))
            .fetchOne()
            ?.toCardPaymentModel()

    fun findCardPaymentByStripePaymentIntentId(stripePaymentIntentId: String): CardPayment? =
        dsl.selectFrom(PAYMENTS)
            .where(PAYMENTS.STRIPE_PAYMENT_INTENT_ID.eq(stripePaymentIntentId))
            .fetchOne()
            ?.toCardPaymentModel()

    fun findCardPaymentByStripeChargeId(stripeChargeId: String): CardPayment? =
        dsl.selectFrom(PAYMENTS)
            .where(PAYMENTS.STRIPE_CHARGE_ID.eq(stripeChargeId))
            .fetchOne()
            ?.toCardPaymentModel()

    fun findCardPaymentsByRentChargeIdCursor(rentChargeId: Long, startAfterId: Long?, limit: Int): List<CardPayment> =
        dsl.selectFrom(PAYMENTS)
            .where(PAYMENTS.RENT_CHARGE_ID.eq(rentChargeId))
            .and(PAYMENTS.PROVIDER.eq("STRIPE"))
            .and(if (startAfterId != null) PAYMENTS.ID.gt(startAfterId) else DSL.noCondition())
            .orderBy(PAYMENTS.ID)
            .limit(limit)
            .fetch()
            .map { it.toCardPaymentModel() }

    fun insertCardPayment(payment: CardPayment): CardPayment {
        val record = dsl.newRecord(PAYMENTS).apply {
            rentChargeId = payment.rentChargeId
            amount = payment.amount
            paymentMethod = "CARD"
            provider = "STRIPE"
            status = payment.status.name
            savedCardId = payment.savedCardId
            recordedBy = "SYSTEM"
        }
        record.store()
        return payment.copy(id = record.id!!)
    }

    fun updateCardPayment(payment: CardPayment): CardPayment {
        dsl.update(PAYMENTS)
            .set(PAYMENTS.STATUS, payment.status.name)
            .set(PAYMENTS.STRIPE_PAYMENT_INTENT_ID, payment.stripePaymentIntentId)
            .set(PAYMENTS.STRIPE_CHARGE_ID, payment.stripeChargeId)
            .set(PAYMENTS.STRIPE_REFUND_ID, payment.stripeRefundId)
            .set(PAYMENTS.FAILURE_CODE, payment.failureCode)
            .set(PAYMENTS.FAILURE_MESSAGE, payment.failureMessage)
            .where(PAYMENTS.ID.eq(payment.id))
            .execute()
        return payment
    }

    // --- Webhook deduplication ---

    fun webhookEventExists(stripeEventId: String): Boolean =
        dsl.fetchExists(
            dsl.selectFrom(STRIPE_WEBHOOK_EVENTS)
                .where(STRIPE_WEBHOOK_EVENTS.STRIPE_EVENT_ID.eq(stripeEventId))
        )

    fun insertWebhookEvent(stripeEventId: String, eventType: String) {
        dsl.newRecord(STRIPE_WEBHOOK_EVENTS).apply {
            this.stripeEventId = stripeEventId
            this.eventType = eventType
        }.store()
    }

    // --- Rent charge helpers ---

    fun findChargeForTenant(rentChargeId: Long, tenantId: Long): RentCharge? =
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
                RentCharge(
                    id = it[RENT_CHARGES.ID]!!,
                    leaseId = it[RENT_CHARGES.LEASE_ID]!!,
                    amount = it[RENT_CHARGES.AMOUNT]!!,
                    status = RentChargeStatus.valueOf(it[RENT_CHARGES.STATUS]!!),
                    dueDate = it[RENT_CHARGES.DUE_DATE]!!,
                    createdAt = it[RENT_CHARGES.CREATED_AT]!!.toInstant(ZoneOffset.UTC),
                )
            }

    fun updateRentChargeStatus(rentChargeId: Long, status: RentChargeStatus) {
        dsl.update(RENT_CHARGES)
            .set(RENT_CHARGES.STATUS, status.name)
            .where(RENT_CHARGES.ID.eq(rentChargeId))
            .execute()
    }

    // --- Record mappers ---

    private fun SavedCardsRecord.toModel() = SavedCard(
        id = id!!,
        tenantId = tenantId!!,
        stripePaymentMethodId = stripePaymentMethodId!!,
        cardBrand = cardBrand!!,
        lastFour = lastFour!!,
        expMonth = expMonth!!.toInt(),
        expYear = expYear!!.toInt(),
        isDefault = isDefault!!,
        createdAt = createdAt!!.toInstant(ZoneOffset.UTC),
    )

    private fun PaymentsRecord.toCardPaymentModel() = CardPayment(
        id = id!!,
        rentChargeId = rentChargeId!!,
        savedCardId = savedCardId!!,
        amount = amount!!,
        status = CardPaymentStatus.valueOf(status!!),
        stripePaymentIntentId = stripePaymentIntentId,
        stripeChargeId = stripeChargeId,
        stripeRefundId = stripeRefundId,
        failureCode = failureCode,
        failureMessage = failureMessage,
        createdAt = createdAt!!.toInstant(ZoneOffset.UTC),
    )
}
