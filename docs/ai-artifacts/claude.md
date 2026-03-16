# CLAUDE.md — Implementation Briefing

Read this file completely before writing any code.

---

## Step 1: Read these existing files first

Before writing anything, internalize these files to understand the exact patterns
this codebase uses. Every new file must follow these conventions precisely.

```
src/main/kotlin/com/ender/takehome/ledger/LedgerApi.kt
src/main/kotlin/com/ender/takehome/ledger/LedgerModule.kt
src/main/kotlin/com/ender/takehome/ledger/LedgerDataAccess.kt
src/main/kotlin/com/ender/takehome/tenant/TenantDataAccess.kt
src/main/kotlin/com/ender/takehome/dto/request/Requests.kt
src/main/kotlin/com/ender/takehome/dto/response/Responses.kt
src/main/kotlin/com/ender/takehome/config/SecurityConfig.kt
src/main/kotlin/com/ender/takehome/config/JwtAuthenticationFilter.kt
src/main/kotlin/com/ender/takehome/config/UserPrincipal.kt
src/main/kotlin/com/ender/takehome/config/TransactionHelper.kt
src/main/kotlin/com/ender/takehome/exception/GlobalExceptionHandler.kt
src/main/resources/db/migration/V1__initial_schema.sql
src/main/resources/db/migration/V3__rename_manual_payments_to_payments.sql
src/main/resources/application.yml
build.gradle.kts
```

**Design spec:**
- `docs/ai-artifacts/stripe-payment-design.md` — data model, API design, lifecycle, tradeoffs
- `docs/ai-artifacts/design-decisions-and-research.md` — 11 design decisions with rationale

---

## Step 2: Architecture rules

### This codebase uses jOOQ, NOT JPA

**Never use:**
- `@Entity`, `@Table`, `@Column`, `@Id`, `@GeneratedValue`
- `JpaRepository`, `CrudRepository`, `@Repository`
- `@Transactional` on any class or method
- HQL or JPQL queries

**Always use:**
- jOOQ DSL for all DB queries — follow `LedgerDataAccess.kt` exactly
- `TransactionHelper.executeWithRetry { }` for multi-write operations
- Generated jOOQ classes from `com.ender.takehome.generated.tables.*`

### Three-file module pattern

Every feature follows this exact structure — no exceptions:

```
StripeApi.kt         — @RestController, HTTP only, delegates to module
StripeDataAccess.kt  — @Component, jOOQ queries only, no business logic
StripeModule.kt      — @Component, all business logic, calls data access + StripeClient
```

### jOOQ data access pattern

Follow `LedgerDataAccess.kt` exactly. Key patterns:

```kotlin
@Component
class StripeDataAccess(private val dsl: DSLContext) {

    fun saveSavedCard(card: SavedCard): SavedCard {
        if (card.id == 0L) {
            val record = dsl.newRecord(SAVED_CARDS).apply {
                tenantId = card.tenantId
                stripePaymentMethodId = card.stripePaymentMethodId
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

    fun findCardsByTenantIdCursor(tenantId: Long, startAfterId: Long?, limit: Int): List<SavedCard> =
        dsl.selectFrom(SAVED_CARDS)
            .where(SAVED_CARDS.TENANT_ID.eq(tenantId))
            .and(if (startAfterId != null) SAVED_CARDS.ID.gt(startAfterId) else DSL.noCondition())
            .orderBy(SAVED_CARDS.ID)
            .limit(limit)
            .fetch()
            .map { it.toModel() }

    private fun SavedCardsRecord.toModel() = SavedCard(
        id = id!!,
        tenantId = tenantId!!,
        stripePaymentMethodId = stripePaymentMethodId!!,
        createdAt = createdAt!!.toInstant(ZoneOffset.UTC),
    )
}
```

### Transactions

Use `TransactionHelper.executeWithRetry { }` for any operation spanning multiple DB writes.
Never use `@Transactional`.

```kotlin
transactionHelper.executeWithRetry {
    dataAccess.updatePaymentStatus(paymentId, CardPaymentStatus.SUCCEEDED)
    dataAccess.updateRentChargeStatus(rentChargeId, RentChargeStatus.PAID)
}
```

### Authentication and UserPrincipal

`UserPrincipal` has a static `current()` helper — use it wherever you need the caller:

```kotlin
val principal = UserPrincipal.current()
val tenantId = principal.tenantId  // nullable — null for PMs
```

`UserPrincipal` fields: `userId: Long`, `email: String`, `role: UserRole`,
`tenantId: Long?` (null for PMs), `pmId: Long?` (null for tenants).

**Never trust a client-supplied tenantId.** Always use `UserPrincipal.current().tenantId`.

### Role checks on controllers

```kotlin
@PreAuthorize("hasRole('TENANT')")
@PreAuthorize("hasRole('PROPERTY_MANAGER')")
```

### Ownership violations return 404, not 403

Throw `ResourceNotFoundException` for ownership violations. Never return `403` —
it leaks the existence of resources belonging to other tenants.

### Request/Response DTOs

- All request DTOs in `dto/request/Requests.kt`
- All response DTOs in `dto/response/Responses.kt`
- Response classes always have `companion object { fun from(model: X): XResponse }`
- Jakarta validation: `@field:NotNull`, `@field:NotBlank`, `@field:Positive`, `@field:DecimalMin("0.01")`
- Use `@Valid` on `@RequestBody`
- `GlobalExceptionHandler` handles validation errors — do not add custom error handling

### Pagination

- `CursorPage<T>` for all list endpoints
- Cursor param: `startAfterId: Long?`, default limit: 20
- `CursorPage.sanitizeLimit(limit)` then fetch `sanitized + 1` rows, then `CursorPage.of(items, sanitized)`

### Money

Always `BigDecimal`. Stripe needs cents: `amount.multiply(BigDecimal(100)).toLong()`

### DB conventions — match existing schema exactly

- IDs: `BIGINT AUTO_INCREMENT PRIMARY KEY`
- Timestamps: `TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP`
- Money: `DECIMAL(10, 2) NOT NULL`
- Status fields: `VARCHAR NOT NULL` with `CHECK` constraint — NOT MySQL ENUM
- Indexes: standalone `CREATE INDEX` statements — not inline inside `CREATE TABLE`
- All column names: snake_case

---

## Step 3: SecurityConfig change required

Add the Stripe webhook to `permitAll()`. Stripe cannot send a JWT — it is authenticated
via HMAC signature instead:

```kotlin
.authorizeHttpRequests {
    it.requestMatchers("/api/auth/**").permitAll()
        .requestMatchers("/api/stripe/webhook").permitAll()
        .anyRequest().authenticated()
}
```

---

## Step 4: Stripe integration

### ⚠️ Verify Stripe SDK methods before writing them

The Stripe Java SDK changes its API surface between major versions. Do not write
Stripe SDK code from memory. Before implementing `StripeClientImpl`, look up the
actual method signatures in the Javadoc:

**https://stripe.dev/stripe-java/**

Key classes to verify:
- `CustomerCreateParams.Builder`
- `SetupIntentCreateParams.Builder` — confirm `addPaymentMethodType("card")` exists
- `PaymentIntentCreateParams.Builder` — confirm `setOffSession()` accepts a Boolean (some versions use an enum)
- `EventDataObjectDeserializer` — for deserializing webhook event data
- `Webhook.constructEvent()` — for signature verification

**If you cannot confirm a method exists, write a stub with a `// TODO: verify` comment.**
A compile error is cheaper than a wrong charge. Do not guess.

Also: do not invent Gradle task names. Check `build.gradle.kts` for the actual registered
task name before running jOOQ codegen — do not assume it is `generateJooq`.

### Dependency

```kotlin
implementation("com.stripe:stripe-java:26.3.0")
```

### Configuration — add to `application.yml`

```yaml
stripe:
  secret-key: ${STRIPE_SECRET_KEY:sk_test_placeholder}
  webhook-secret: ${STRIPE_WEBHOOK_SECRET:whsec_placeholder}
```

### StripeConfig.kt

```kotlin
@Configuration
@ConfigurationProperties(prefix = "stripe")
data class StripeConfig(
    var secretKey: String = "",
    var webhookSecret: String = ""
) {
    @PostConstruct
    fun init() {
        Stripe.apiKey = secretKey
    }
}
```

### StripeClient interface

All Stripe SDK calls go through this interface. Never call the SDK from `StripeModule`.

```kotlin
interface StripeClient {
    fun createCustomer(email: String, name: String): String
    fun createSetupIntent(customerId: String): String
    fun retrievePaymentMethod(paymentMethodId: String): PaymentMethodDetails
    fun createPaymentIntent(
        customerId: String,
        paymentMethodId: String,
        amountCents: Long,
        idempotencyKey: String,
    ): PaymentIntentResult
    fun createRefund(paymentIntentId: String): String
}
```

Real implementation `StripeClientImpl` lives in `config/`. Tests inject `mockk<StripeClient>()`.

### Stripe SDK code patterns — verify before using

**PaymentIntent creation:**
```kotlin
// ⚠️ VERIFY: confirm setOffSession() accepts Boolean in your SDK version
// Check: https://stripe.dev/stripe-java/com/stripe/param/PaymentIntentCreateParams.Builder.html
val params = PaymentIntentCreateParams.builder()
    .setAmount(amountInCents)   // Stripe uses cents — convert: amount.multiply(BigDecimal(100)).toLong()
    .setCurrency("usd")
    .setCustomer(stripeCustomerId)
    .setPaymentMethod(stripePaymentMethodId)
    .setConfirm(true)
    .setOffSession(true)
    .build()
val paymentIntent = PaymentIntent.create(params)
```

**Idempotency key on Stripe API calls:**
```kotlin
val requestOptions = RequestOptions.builder()
    .setIdempotencyKey(idempotencyKey)
    .build()
PaymentIntent.create(params, requestOptions)
```

**Webhook event deserialization:**
```kotlin
// ⚠️ VERIFY: use dataObjectDeserializer.getObject(), not event.data.object directly
// Check: https://stripe.dev/stripe-java/com/stripe/model/EventDataObjectDeserializer.html
val stripeObject = event.dataObjectDeserializer.getObject()
    .orElseThrow { RuntimeException("Failed to deserialize Stripe event") }
// Then cast: stripeObject as PaymentIntent  (or Charge for refund events)
```

**Webhook signature verification:**
```kotlin
// Throws SignatureVerificationException if invalid — catch it and return 400
val event = Webhook.constructEvent(payload, sigHeader, stripeConfig.webhookSecret)
```

---

## Step 5: Payment flow — critical details

### Insert INITIATED before calling Stripe

```kotlin
// 1. Validate ownership and no duplicate
// 2. Insert row as INITIATED before calling Stripe
var payment = dataAccess.savePayment(CardPayment(status = CardPaymentStatus.INITIATED, ...))

// 3. Call Stripe — catch ALL exceptions
return try {
    val result = stripeClient.createPaymentIntent(...)
    dataAccess.updatePayment(payment.copy(
        status = CardPaymentStatus.PROCESSING,
        stripePaymentIntentId = result.paymentIntentId,
    ))
} catch (e: Exception) {
    // Never leave a row stranded in INITIATED
    dataAccess.updatePayment(payment.copy(status = CardPaymentStatus.FAILED))
    throw e
}
```

### Webhook handler

```kotlin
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

    if (stripeModule.isWebhookAlreadyProcessed(event.id)) {
        return ResponseEntity.ok().build()
    }

    when (event.type) {
        "payment_intent.succeeded"      -> stripeModule.handlePaymentSucceeded(event)
        "payment_intent.payment_failed" -> stripeModule.handlePaymentFailed(event)
        "payment_intent.canceled"       -> stripeModule.handlePaymentCanceled(event)
        "charge.refunded"               -> stripeModule.handleRefund(event)
        "setup_intent.succeeded"        -> stripeModule.handleSetupSucceeded(event)
    }

    stripeModule.recordWebhookProcessed(event.id, event.type)
    return ResponseEntity.ok().build()
}
```

Unknown events are silently ignored — always return 200 so Stripe stops retrying.

### Dual webhook lookup

Refund events are keyed by Charge ID, not PaymentIntent ID. Store `stripe_charge_id`
when processing `payment_intent.succeeded`. Use two lookup paths:

```kotlin
dataAccess.findPaymentByStripePaymentIntentId(id)  // for payment events
dataAccess.findPaymentByStripeChargeId(id)          // for refund events
```

### jOOQ column naming

DB column `last_four` → jOOQ accessor is `lastFour`, not `last4`.
Model field and DTO must use `lastFour`.

### ⚠️ saved_card_id is a Long, not a Stripe pm_xxx string

The `payments.saved_card_id` column is a `BIGINT` FK referencing the local
`saved_cards.id` — jOOQ generates it as `Long`. It is NOT the Stripe `pm_xxxxx`
string. These are two different identifiers:

- `savedCardId: Long` — local database primary key (use for DB lookups and FK references)
- `stripePaymentMethodId: String` — the `pm_xxxxx` string Stripe uses (use when calling Stripe API)

Never pass `savedCardId` to a Stripe API call. Always look up the `SavedCard` record
first to get its `stripePaymentMethodId`, then pass that to Stripe.

---

## Step 6: Test patterns

### Unit tests — follow `LedgerModuleTest.kt`

```kotlin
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
}
```

### Integration tests — extend `IntegrationTestBase`

```kotlin
class StripeIntegrationTest : IntegrationTestBase() {

    @MockkBean
    private lateinit var stripeClient: StripeClient

    @Test
    fun `POST api cards setup - returns client secret`() {
        val token = loginAs("alice.johnson@email.com")
        every { stripeClient.createCustomer(any(), any()) } returns "cus_test"
        every { stripeClient.createSetupIntent(any()) } returns "seti_test_secret"

        mockMvc.perform(
            post("/api/cards/setup")
                .header("Authorization", "Bearer $token")
        ).andExpect(status().isOk)
         .andExpect(jsonPath("$.clientSecret").value("seti_test_secret"))
    }
}
```

Uses MockMvc + MockK. The `IntegrationTestBase` spins up ElasticMQ via Testcontainers.
H2 is used as the test database.

---

## Step 7: Code quality rules

**Never:**
- Store raw card numbers
- Use `Float` or `Double` for money
- Call Stripe without try/catch
- Trust client-supplied `tenantId`
- Process webhook without HMAC verification
- Use JPA annotations
- Leave a payment row in `INITIATED`

**Always:**
- Use `TransactionHelper.executeWithRetry` for multi-write operations
- Log errors with payment ID, tenant ID, Stripe error code
- Validate inputs with Jakarta annotations
- Return: `201` for creates, `202` for async payment initiation, `204` for deletes,
  `409` for duplicate in-flight payments, `400` for bad webhook signatures

---

## Step 8: Files reference

### Do NOT modify these existing files
- Any existing `*Api.kt`, `*Module.kt`, `*DataAccess.kt` files
- `LedgerApi.kt` — existing payment endpoints stay as-is
- All existing model classes in `model/`
- All existing Flyway migrations (`V1__` through `V3__`)
- `docker-compose.yml`
- `TestFixtures.kt` — add to it but don't change existing fixtures

### DO modify these files
- `Requests.kt` — add new request DTOs
- `Responses.kt` — add new response DTOs
- `SecurityConfig.kt` — add `/api/stripe/webhook` to permit-all
- `application.yml` — add Stripe config block
- `build.gradle.kts` — add Stripe dependency
- `README.md` — add Stripe setup and API documentation

### ⚠️ Do NOT write the "How you used AI" section in README.md

Leave this placeholder and fill it in by hand after implementation is complete:

```
## How I Used AI

[To be written by hand after implementation is complete]
```

This section must reflect the actual experience — including corrections, surprises,
and judgment calls made during implementation. It should not be AI-generated.

---

## Step 9: Commit sequence

Work one commit at a time. After each commit, validate before moving on.

| Commit | Validation before proceeding |
|---|---|
| `feat: add Flyway migrations for Stripe payment tables and indexes` | `./gradlew build` passes, jOOQ classes generated for new tables, existing tests pass |
| `feat: add Stripe dependency, StripeConfig, and StripeClient interface` | `./gradlew build` passes, no compilation errors |
| `feat: add StripeDataAccess with saved card and payment queries` | `./gradlew build` passes, existing tests still pass |
| `feat: add saved card management endpoints` | `./gradlew build` passes, manually test setup-intent and list-cards via curl |
| `feat: add payment initiation with INITIATED status and crash safety` | `./gradlew build` passes, manually test payment initiation via curl |
| `feat: add Stripe webhook handler with deduplication and lifecycle reconciliation` | `./gradlew build` passes, test webhook with Stripe CLI |
| `feat: add PM refund endpoint` | `./gradlew build` passes |
| `test: add unit tests for StripeModule` | `./gradlew test` — all unit tests green |
| `test: add integration tests for full payment flow` | `./gradlew test integrationTest` — all tests green |
| `docs: update README with Stripe setup, API reference, and curl examples` | README renders correctly, curl examples work end to end |

**Never commit broken code.** If `./gradlew build` fails, fix it before committing.
