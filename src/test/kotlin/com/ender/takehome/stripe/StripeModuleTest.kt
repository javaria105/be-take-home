package com.ender.takehome.stripe

import com.ender.takehome.config.PaymentIntentResult
import com.ender.takehome.config.PaymentMethodDetails
import com.ender.takehome.config.StripeClient
import com.ender.takehome.config.StripeException
import com.ender.takehome.config.TransactionHelper
import com.ender.takehome.exception.ResourceNotFoundException
import com.ender.takehome.model.RentCharge
import com.ender.takehome.model.RentChargeStatus
import io.mockk.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class StripeModuleTest {

    private val dataAccess = mockk<StripeDataAccess>()
    private val stripeClient = mockk<StripeClient>()
    private val transactionHelper = mockk<TransactionHelper>()
    private val module = StripeModule(dataAccess, stripeClient, transactionHelper)

    @BeforeEach
    fun setUp() {
        clearMocks(dataAccess, stripeClient, transactionHelper)
        every { transactionHelper.executeWithRetry<Any>(any(), any(), any()) } answers {
            thirdArg<() -> Any>().invoke()
        }
    }

    // --- Helpers ---

    private fun savedCard(
        id: Long = 1L,
        tenantId: Long = 1L,
        stripePaymentMethodId: String = "pm_test",
        isDefault: Boolean = false,
    ) = SavedCard(
        id = id,
        tenantId = tenantId,
        stripePaymentMethodId = stripePaymentMethodId,
        cardBrand = "visa",
        lastFour = "4242",
        expMonth = 12,
        expYear = 2027,
        isDefault = isDefault,
    )

    private fun rentCharge(
        id: Long = 1L,
        status: RentChargeStatus = RentChargeStatus.PENDING,
    ) = RentCharge(
        id = id,
        leaseId = 1L,
        amount = BigDecimal("1500.00"),
        dueDate = LocalDate.now(),
        status = status,
        createdAt = Instant.now(),
    )

    private fun cardPayment(
        id: Long = 1L,
        rentChargeId: Long = 1L,
        status: CardPaymentStatus = CardPaymentStatus.PROCESSING,
        stripePaymentIntentId: String? = "pi_test",
        stripeChargeId: String? = "ch_test",
    ) = CardPayment(
        id = id,
        rentChargeId = rentChargeId,
        savedCardId = 1L,
        amount = BigDecimal("1500.00"),
        status = status,
        stripePaymentIntentId = stripePaymentIntentId,
        stripeChargeId = stripeChargeId,
    )

    // --- Card management ---

    @Test
    fun `addCard - first card is set as default`() {
        every { stripeClient.retrievePaymentMethod("pm_test") } returns
            PaymentMethodDetails("pm_test", "visa", "4242", 12, 2027)
        every { dataAccess.countCardsByTenantId(1L) } returns 0
        every { dataAccess.clearDefaultCards(1L) } just runs
        every { dataAccess.saveSavedCard(any()) } answers { firstArg() }

        val result = module.addCard(1L, "pm_test")

        assertTrue(result.isDefault)
    }

    @Test
    fun `addCard - subsequent cards are not default`() {
        every { stripeClient.retrievePaymentMethod("pm_test2") } returns
            PaymentMethodDetails("pm_test2", "mastercard", "1234", 6, 2026)
        every { dataAccess.countCardsByTenantId(1L) } returns 1
        every { dataAccess.saveSavedCard(any()) } answers { firstArg() }

        val result = module.addCard(1L, "pm_test2")

        assertFalse(result.isDefault)
    }

    @Test
    fun `deleteCard - throws if card does not belong to tenant`() {
        every { dataAccess.findSavedCardById(1L) } returns savedCard(tenantId = 2L)

        assertThrows<ResourceNotFoundException> {
            module.deleteCard(tenantId = 1L, cardId = 1L)
        }
        verify(exactly = 0) { stripeClient.detachPaymentMethod(any()) }
    }

    @Test
    fun `deleteCard - detaches from Stripe and deletes local record`() {
        every { dataAccess.findSavedCardById(1L) } returns savedCard(tenantId = 1L)
        every { stripeClient.detachPaymentMethod("pm_test") } just runs
        every { dataAccess.deleteSavedCard(1L) } just runs

        module.deleteCard(tenantId = 1L, cardId = 1L)

        verify(exactly = 1) { stripeClient.detachPaymentMethod("pm_test") }
        verify(exactly = 1) { dataAccess.deleteSavedCard(1L) }
    }

    // --- Payment initiation ---

    @Test
    fun `initiatePayment - throws if rent charge does not belong to tenant`() {
        every { dataAccess.findChargeForTenant(99L, 1L) } returns null

        assertThrows<ResourceNotFoundException> {
            module.initiatePayment(tenantId = 1L, rentChargeId = 99L, savedCardId = 1L)
        }
    }

    @Test
    fun `initiatePayment - throws 409 if charge is already paid`() {
        every { dataAccess.findChargeForTenant(1L, 1L) } returns rentCharge(status = RentChargeStatus.PAID)
        every { dataAccess.findActiveCardPaymentForCharge(1L) } returns null

        assertThrows<ResponseStatusException> {
            module.initiatePayment(tenantId = 1L, rentChargeId = 1L, savedCardId = 1L)
        }
    }

    @Test
    fun `initiatePayment - throws 409 if payment already in progress`() {
        every { dataAccess.findChargeForTenant(1L, 1L) } returns rentCharge()
        every { dataAccess.findActiveCardPaymentForCharge(1L) } returns
            cardPayment(status = CardPaymentStatus.PROCESSING)

        assertThrows<ResponseStatusException> {
            module.initiatePayment(tenantId = 1L, rentChargeId = 1L, savedCardId = 1L)
        }
    }

    @Test
    fun `initiatePayment - throws if card does not belong to tenant`() {
        every { dataAccess.findChargeForTenant(1L, 1L) } returns rentCharge()
        every { dataAccess.findActiveCardPaymentForCharge(1L) } returns null
        every { dataAccess.findSavedCardById(1L) } returns savedCard(tenantId = 2L)

        assertThrows<ResourceNotFoundException> {
            module.initiatePayment(tenantId = 1L, rentChargeId = 1L, savedCardId = 1L)
        }
    }

    @Test
    fun `initiatePayment - transitions to FAILED if Stripe throws, never leaves INITIATED`() {
        every { dataAccess.findChargeForTenant(1L, 1L) } returns rentCharge()
        every { dataAccess.findActiveCardPaymentForCharge(1L) } returns null
        every { dataAccess.findSavedCardById(1L) } returns savedCard(tenantId = 1L)
        every { dataAccess.findStripeCustomerIdByTenantId(1L) } returns "cus_test"
        val initiated = cardPayment(status = CardPaymentStatus.INITIATED, stripePaymentIntentId = null)
        every { dataAccess.insertCardPayment(any()) } returns initiated
        every { stripeClient.createPaymentIntent(any(), any(), any(), any()) } throws
            StripeException("Stripe error", RuntimeException())
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }

        assertThrows<StripeException> {
            module.initiatePayment(tenantId = 1L, rentChargeId = 1L, savedCardId = 1L)
        }

        verify(exactly = 1) {
            dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.FAILED })
        }
        verify(exactly = 0) {
            dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.INITIATED })
        }
    }

    @Test
    fun `initiatePayment - succeeds and returns PROCESSING payment`() {
        every { dataAccess.findChargeForTenant(1L, 1L) } returns rentCharge()
        every { dataAccess.findActiveCardPaymentForCharge(1L) } returns null
        every { dataAccess.findSavedCardById(1L) } returns savedCard(tenantId = 1L)
        every { dataAccess.findStripeCustomerIdByTenantId(1L) } returns "cus_test"
        val initiated = cardPayment(status = CardPaymentStatus.INITIATED, stripePaymentIntentId = null)
        every { dataAccess.insertCardPayment(any()) } returns initiated
        every { stripeClient.createPaymentIntent(any(), any(), any(), any()) } returns
            PaymentIntentResult("pi_test", "ch_test", "processing")
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }

        module.initiatePayment(tenantId = 1L, rentChargeId = 1L, savedCardId = 1L)

        verify(exactly = 1) {
            dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.PROCESSING })
        }
    }

    // --- Webhook handling ---

    @Test
    fun `handlePaymentSucceeded - transitions to SUCCEEDED and marks charge PAID`() {
        val payment = cardPayment(status = CardPaymentStatus.PROCESSING)
        every { dataAccess.findCardPaymentByStripePaymentIntentId("pi_test") } returns payment
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }
        every { dataAccess.updateRentChargeStatus(any(), any()) } just runs

        module.handlePaymentSucceeded("pi_test", "ch_test")

        verify { dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.SUCCEEDED }) }
        verify { dataAccess.updateRentChargeStatus(payment.rentChargeId, RentChargeStatus.PAID) }
    }

    @Test
    fun `handlePaymentSucceeded - is idempotent for already succeeded payment`() {
        val payment = cardPayment(status = CardPaymentStatus.SUCCEEDED)
        every { dataAccess.findCardPaymentByStripePaymentIntentId("pi_test") } returns payment

        module.handlePaymentSucceeded("pi_test", "ch_test")

        verify(exactly = 0) { dataAccess.updateCardPayment(any()) }
    }

    @Test
    fun `handlePaymentFailed - transitions to FAILED with failure code`() {
        val payment = cardPayment(status = CardPaymentStatus.PROCESSING)
        every { dataAccess.findCardPaymentByStripePaymentIntentId("pi_test") } returns payment
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }

        module.handlePaymentFailed("pi_test", "card_declined", "Your card was declined")

        verify {
            dataAccess.updateCardPayment(match {
                it.status == CardPaymentStatus.FAILED &&
                it.failureCode == "card_declined" &&
                it.failureMessage == "Your card was declined"
            })
        }
    }

    @Test
    fun `handleRefund - full refund transitions to REFUNDED and reverts charge to PENDING`() {
        val payment = cardPayment(status = CardPaymentStatus.SUCCEEDED, stripeChargeId = "ch_test")
        every { dataAccess.findCardPaymentByStripeChargeId("ch_test") } returns payment
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }
        every { dataAccess.updateRentChargeStatus(any(), any()) } just runs

        module.handleRefund("ch_test", isFullRefund = true)

        verify { dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.REFUNDED }) }
        verify { dataAccess.updateRentChargeStatus(payment.rentChargeId, RentChargeStatus.PENDING) }
    }

    @Test
    fun `handleRefund - partial refund transitions to PARTIALLY_REFUNDED`() {
        val payment = cardPayment(status = CardPaymentStatus.SUCCEEDED, stripeChargeId = "ch_test")
        every { dataAccess.findCardPaymentByStripeChargeId("ch_test") } returns payment
        every { dataAccess.updateCardPayment(any()) } answers { firstArg() }

        module.handleRefund("ch_test", isFullRefund = false)

        verify { dataAccess.updateCardPayment(match { it.status == CardPaymentStatus.PARTIALLY_REFUNDED }) }
        verify(exactly = 0) { dataAccess.updateRentChargeStatus(any(), any()) }
    }

    @Test
    fun `handleRefund - is idempotent for already refunded payment`() {
        val payment = cardPayment(status = CardPaymentStatus.REFUNDED, stripeChargeId = "ch_test")
        every { dataAccess.findCardPaymentByStripeChargeId("ch_test") } returns payment

        module.handleRefund("ch_test", isFullRefund = true)

        verify(exactly = 0) { dataAccess.updateCardPayment(any()) }
    }

    @Test
    fun `webhookAlreadyProcessed - returns true if event already processed`() {
        every { dataAccess.webhookEventExists("evt_test") } returns true

        assertTrue(module.webhookAlreadyProcessed("evt_test"))
    }

    @Test
    fun `webhookAlreadyProcessed - returns false if event not yet processed`() {
        every { dataAccess.webhookEventExists("evt_new") } returns false

        assertFalse(module.webhookAlreadyProcessed("evt_new"))
    }
}
