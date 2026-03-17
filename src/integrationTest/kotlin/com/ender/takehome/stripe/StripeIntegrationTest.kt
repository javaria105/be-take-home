package com.ender.takehome.stripe

import com.ender.takehome.config.PaymentMethodDetails
import com.ender.takehome.config.StripeClient
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when` as whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:mysql://localhost:3306/takehome",
        "spring.datasource.username=root",
        "spring.datasource.password=password",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jooq.sql-dialect=MYSQL",
        "aws.sqs.endpoint=http://localhost:4566",
        "aws.sqs.queue-url=http://localhost:4566/000000000000/takehome-jobs"
    ]
)
@AutoConfigureMockMvc
@Tag("integration")
class StripeIntegrationTest {

    @MockBean
    private lateinit var stripeClient: StripeClient

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var dataAccess: StripeDataAccess

    @BeforeEach
    fun cleanUp() {
        // Clean stripe test data between runs
        dataAccess.findSavedCardsByTenantIdCursor(2L, null, 100).forEach {
            dataAccess.deleteSavedCard(it.id)
        }
        dataAccess.findSavedCardsByTenantIdCursor(3L, null, 100).forEach {
            dataAccess.deleteSavedCard(it.id)
        }
        dataAccess.findSavedCardsByTenantIdCursor(4L, null, 100).forEach {
            dataAccess.deleteSavedCard(it.id)
        }
}

    private fun loginAs(email: String): String {
        val response = mockMvc.perform(
            post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email": "$email", "password": "password"}""")
        )
            .andExpect(status().isOk)
            .andReturn()
        return objectMapper.readTree(response.response.contentAsString)["token"].asText()
    }

    @Test
    fun `POST api cards setup - creates setup intent and returns client secret`() {
        whenever(stripeClient.createCustomer(anyString(), anyString())).thenReturn("cus_test123")
        whenever(stripeClient.createSetupIntent(anyString())).thenReturn("seti_test_secret")

        val token = loginAs("alice.johnson@email.com")

        mockMvc.perform(
            post("/api/cards/setup")
                .header("Authorization", "Bearer $token")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.clientSecret").value("seti_test_secret"))
    }

    @Test
    fun `POST api cards - adds card and returns saved card response`() {
        whenever(stripeClient.createCustomer(anyString(), anyString())).thenReturn("cus_test456")
        whenever(stripeClient.createSetupIntent(anyString())).thenReturn("seti_test_secret")
        whenever(stripeClient.retrievePaymentMethod(anyString())).thenReturn(
            PaymentMethodDetails("pm_test456", "visa", "4242", 12, 2027)
        )

        val token = loginAs("bob.smith@email.com")

        mockMvc.perform(
            post("/api/cards/setup")
                .header("Authorization", "Bearer $token")
        ).andExpect(status().isOk)

        mockMvc.perform(
            post("/api/cards")
                .header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"stripePaymentMethodId": "pm_test456"}""")
        )
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.lastFour").value("4242"))
            .andExpect(jsonPath("$.brand").value("visa"))
            .andExpect(jsonPath("$.isDefault").value(true))
    }

    @Test
    fun `POST api credit-card-payments - returns 404 if charge belongs to different tenant`() {
        whenever(stripeClient.createCustomer(anyString(), anyString())).thenReturn("cus_carol")
        whenever(stripeClient.createSetupIntent(anyString())).thenReturn("seti_secret")
        whenever(stripeClient.retrievePaymentMethod(anyString())).thenReturn(
            PaymentMethodDetails("pm_carol", "mastercard", "1234", 6, 2026)
        )

        val token = loginAs("carol.williams@email.com")

        mockMvc.perform(
            post("/api/cards/setup")
                .header("Authorization", "Bearer $token")
        ).andExpect(status().isOk)

        val cardResponse = mockMvc.perform(
            post("/api/cards")
                .header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"stripePaymentMethodId": "pm_carol"}""")
        ).andExpect(status().isCreated).andReturn()

        val cardId = objectMapper.readTree(cardResponse.response.contentAsString)["id"].asLong()

        // Rent charge 1 belongs to Alice, not Carol
        mockMvc.perform(
            post("/api/credit-card-payments")
                .header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"rentChargeId": 1, "savedCardId": $cardId}""")
        )
            .andExpect(status().isNotFound)
    }

    @Test
    fun `POST api stripe webhook - returns 400 if signature verification fails`() {
        mockMvc.perform(
            post("/api/stripe/webhook")
                .header("Stripe-Signature", "invalid_signature")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"type": "payment_intent.succeeded"}""")
        )
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `GET api cards - returns 403 for property manager role`() {
        val token = loginAs("admin@greenfieldproperties.com")

        mockMvc.perform(
            get("/api/cards")
                .header("Authorization", "Bearer $token")
        )
            .andExpect(status().isForbidden)
    }
}
