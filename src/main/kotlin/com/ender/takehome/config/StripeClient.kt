package com.ender.takehome.config

import com.stripe.model.Customer
import com.stripe.model.PaymentIntent
import com.stripe.model.PaymentMethod
import com.stripe.model.Refund
import com.stripe.model.SetupIntent
import com.stripe.net.RequestOptions
import com.stripe.param.CustomerCreateParams
import com.stripe.param.PaymentIntentCreateParams
import com.stripe.param.RefundCreateParams
import com.stripe.param.SetupIntentCreateParams
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// Thrown when any Stripe API call fails — wraps the underlying Stripe SDK exception
class StripeException(message: String, cause: Throwable) : RuntimeException(message, cause)

data class PaymentMethodDetails(
    val stripePaymentMethodId: String,
    val brand: String,
    val lastFour: String,
    val expMonth: Int,
    val expYear: Int,
)

data class PaymentIntentResult(
    val paymentIntentId: String,
    val chargeId: String?,
    val status: String,
)

interface StripeClient {
    fun createCustomer(email: String, name: String): String
    fun createSetupIntent(customerId: String): String
    fun retrievePaymentMethod(paymentMethodId: String): PaymentMethodDetails
    fun detachPaymentMethod(paymentMethodId: String)
    fun createPaymentIntent(
        customerId: String,
        paymentMethodId: String,
        amountCents: Long,
        idempotencyKey: String,
    ): PaymentIntentResult
    fun createRefund(paymentIntentId: String): String
}

@Component
class StripeClientImpl(private val stripeConfig: StripeConfig) : StripeClient {

    private val log = LoggerFactory.getLogger(StripeClientImpl::class.java)

    override fun createCustomer(email: String, name: String): String =
        try {
            val params = CustomerCreateParams.builder()
                .setEmail(email)
                .setName(name)
                .build()
            Customer.create(params).id
        } catch (e: Exception) {
            log.error("Failed to create Stripe customer email={}: {}", email, e.message)
            throw StripeException("Failed to create Stripe customer for email=$email", e)
        }

    override fun createSetupIntent(customerId: String): String =
        try {
            val params = SetupIntentCreateParams.builder()
                .setCustomer(customerId)
                .addPaymentMethodType("card") // ⚠️ VERIFY: confirm method name in your SDK version
                .build()
            SetupIntent.create(params).clientSecret
        } catch (e: Exception) {
            log.error("Failed to create SetupIntent customerId={}: {}", customerId, e.message)
            throw StripeException("Failed to create SetupIntent for customer=$customerId", e)
        }

    override fun retrievePaymentMethod(paymentMethodId: String): PaymentMethodDetails =
        try {
            val pm = PaymentMethod.retrieve(paymentMethodId)
            // NOTE: Do NOT call pm.attach() here. When the SetupIntent is created with a
            // customer ID and confirmed via Stripe.js on the frontend, Stripe automatically
            // attaches the PaymentMethod to the customer. Calling attach() again will error.
            val card = pm.card
            PaymentMethodDetails(
                stripePaymentMethodId = pm.id,
                brand = card.brand,
                lastFour = card.last4,
                expMonth = card.expMonth.toInt(),
                expYear = card.expYear.toInt(),
            )
        } catch (e: Exception) {
            log.error("Failed to retrieve payment method id={}: {}", paymentMethodId, e.message)
            throw StripeException("Failed to retrieve payment method $paymentMethodId", e)
        }

    override fun detachPaymentMethod(paymentMethodId: String) =
        try {
            PaymentMethod.retrieve(paymentMethodId).detach()
            Unit
        } catch (e: Exception) {
            log.error("Failed to detach payment method id={}: {}", paymentMethodId, e.message)
            throw StripeException("Failed to detach payment method $paymentMethodId", e)
        }

    override fun createPaymentIntent(
        customerId: String,
        paymentMethodId: String,
        amountCents: Long,
        idempotencyKey: String,
    ): PaymentIntentResult =
        try {
            val params = PaymentIntentCreateParams.builder()
                .setAmount(amountCents)
                .setCurrency("usd")
                .setCustomer(customerId)
                .setPaymentMethod(paymentMethodId)
                .setConfirm(true)
                .setOffSession(true)
                .build()
            val requestOptions = RequestOptions.builder()
                .setIdempotencyKey(idempotencyKey)
                .build()
            val intent = PaymentIntent.create(params, requestOptions)
            PaymentIntentResult(
                paymentIntentId = intent.id,
                chargeId = intent.latestCharge,
                status = intent.status,
            )
        } catch (e: Exception) {
            log.error("Failed to create PaymentIntent customerId={} paymentMethodId={}: {}", customerId, paymentMethodId, e.message)
            throw StripeException(
                "Failed to create PaymentIntent for customer=$customerId paymentMethod=$paymentMethodId",
                e,
            )
        }

    override fun createRefund(paymentIntentId: String): String =
        try {
            val params = RefundCreateParams.builder()
                .setPaymentIntent(paymentIntentId)
                .build()
            Refund.create(params).id
        } catch (e: Exception) {
            log.error("Failed to create refund paymentIntentId={}: {}", paymentIntentId, e.message)
            throw StripeException("Failed to create refund for paymentIntent=$paymentIntentId", e)
        }
}
