# Stripe credit card rent payments — design document

**Author:** Javaria  
**Date:** 2026-03-13  
**Status:** Pre-implementation

---

## 1. Overview

This document covers the design for adding credit card rent payments via Stripe to the Ender property management platform. The existing system records offline payments (cash, check) via a PM-only `POST /api/payments` endpoint. This feature adds a self-service tenant-facing flow: tenants save cards via Stripe, then pay rent charges directly through the API.

This document is an AI artifact — it was produced collaboratively with Claude as part of the implementation process, and is included as a deliverable per the assignment brief.

---

## 2. Key decisions before any code

### 2.1 Stripe SetupIntent for card storage (not PaymentMethod directly)

Stripe's recommended flow for saving a card for future use is:
1. Create a `SetupIntent` on the server
2. Return the `client_secret` to the client
3. Client uses Stripe.js to collect card details and confirm the SetupIntent
4. Stripe calls our webhook with `setup_intent.succeeded`
5. We persist the resulting `PaymentMethod` ID against the tenant

We do **not** accept raw card numbers. We never store PAN data. Our DB only stores the Stripe `pm_xxxxx` ID, card brand, last4, and expiry.

### 2.2 PaymentIntent for charging

When a tenant pays a rent charge:
1. We create a `PaymentIntent` with `confirm: true` and the tenant's `customer_id` + `payment_method`
2. We record a `CreditCardPayment` row in status `PROCESSING`
3. Stripe calls our webhook with `payment_intent.succeeded` or `payment_intent.payment_failed`
4. We update the payment status and (on success) mark the `RentCharge` as `PAID`

This means the charge status update is **asynchronous via webhook**, not synchronous. This is intentional and correct — card payments can take seconds to confirm, and we must not block or assume success.

### 2.3 Idempotency

All Stripe API calls include an `Idempotency-Key` header derived from a stable identifier (e.g. `"pay-${rentChargeId}-${tenantId}"`). This prevents double-charges if a request is retried due to a network timeout.

### 2.4 Stripe customer per tenant

Each tenant gets a Stripe `Customer` object created lazily on first card setup. The `customer_id` (`cus_xxxxx`) is stored on the `tenants` table. This is required for saving payment methods and enables future features (e.g. automatic rent collection).

---

## 3. Data model

### 3.1 New column: `tenants.stripe_customer_id`

```sql
ALTER TABLE tenants ADD COLUMN stripe_customer_id VARCHAR(255) NULL;
```

Populated lazily when the tenant initiates their first card setup.

### 3.2 New table: `saved_cards`

```sql
CREATE TABLE saved_cards (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    stripe_payment_method_id  VARCHAR(255)  NOT NULL UNIQUE,
    card_brand          VARCHAR(50)   NOT NULL,   -- "visa", "mastercard", etc.
    last_four           CHAR(4)       NOT NULL,
    exp_month           TINYINT       NOT NULL,
    exp_year            SMALLINT      NOT NULL,
    is_default          BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_saved_cards_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id)
);
```

No raw card numbers. The `stripe_payment_method_id` is the only reference needed to charge.

### 3.3 New table: `credit_card_payments`

```sql
CREATE TABLE credit_card_payments (
    id                      BIGINT AUTO_INCREMENT PRIMARY KEY,
    rent_charge_id          BIGINT          NOT NULL,
    tenant_id               BIGINT          NOT NULL,
    saved_card_id           BIGINT          NOT NULL,
    stripe_payment_intent_id VARCHAR(255)   NOT NULL UNIQUE,
    amount                  DECIMAL(10, 2)  NOT NULL,
    status                  VARCHAR(50)     NOT NULL,   -- see lifecycle below
    failure_code            VARCHAR(255)    NULL,
    failure_message         VARCHAR(1000)   NULL,
    stripe_refund_id        VARCHAR(255)    NULL,
    created_at              DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at              DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_ccp_rent_charge FOREIGN KEY (rent_charge_id) REFERENCES rent_charges(id),
    CONSTRAINT fk_ccp_tenant      FOREIGN KEY (tenant_id)      REFERENCES tenants(id),
    CONSTRAINT fk_ccp_saved_card  FOREIGN KEY (saved_card_id)  REFERENCES saved_cards(id)
);
```

---

## 4. Payment status lifecycle

```
PROCESSING → SUCCEEDED → REFUNDED
           ↘ FAILED
```

| Status | Meaning |
|---|---|
| `PROCESSING` | PaymentIntent created, awaiting Stripe confirmation |
| `SUCCEEDED` | Stripe confirmed payment; rent charge marked PAID |
| `FAILED` | Stripe declined or error; rent charge remains PENDING |
| `REFUNDED` | Full refund issued via Stripe; rent charge reverts to PENDING |

Transitions are only driven by Stripe webhooks (never by direct API calls from clients). This prevents clients from lying about payment outcomes.

---

## 5. API design

### 5.1 Card management (tenant-only)

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/cards/setup` | Create a SetupIntent; returns `client_secret` for Stripe.js |
| `POST` | `/api/cards` | Save a confirmed card (called after Stripe.js confirms the SetupIntent) |
| `GET` | `/api/cards` | List the calling tenant's saved cards |
| `DELETE` | `/api/cards/{id}` | Remove a saved card |

**`POST /api/cards/setup` response:**
```json
{
  "clientSecret": "seti_xxx_secret_yyy"
}
```

**`POST /api/cards` request:**
```json
{
  "stripePaymentMethodId": "pm_xxxxx"
}
```

**`GET /api/cards` response:**
```json
{
  "content": [
    {
      "id": 1,
      "brand": "visa",
      "lastFour": "4242",
      "expMonth": 12,
      "expYear": 2027,
      "isDefault": true
    }
  ],
  "hasMore": false
}
```

### 5.2 Credit card payments (tenant-only)

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/credit-card-payments` | Initiate a payment for a rent charge |
| `GET` | `/api/credit-card-payments?rentChargeId={id}` | Get payment history for a charge |

**`POST /api/credit-card-payments` request:**
```json
{
  "rentChargeId": 42,
  "savedCardId": 1
}
```

**`POST /api/credit-card-payments` response (202 Accepted):**
```json
{
  "id": 7,
  "rentChargeId": 42,
  "amount": "1500.00",
  "status": "PROCESSING",
  "cardBrand": "visa",
  "lastFour": "4242",
  "createdAt": "2026-03-13T14:00:00Z"
}
```

Returns `202 Accepted` (not `201`) because the payment is not complete — it is processing.

### 5.3 Stripe webhook

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/stripe/webhook` | Receives Stripe events; signature-verified |

Handled events:
- `setup_intent.succeeded` — attach PaymentMethod to Customer
- `payment_intent.succeeded` — mark payment SUCCEEDED, mark rent charge PAID
- `payment_intent.payment_failed` — mark payment FAILED with failure code/message
- `payment_intent.canceled` — mark payment FAILED
- `charge.refunded` — mark payment REFUNDED, revert rent charge to PENDING

Unrecognised events return `200 OK` immediately (Stripe requires 2xx or it retries).

---

## 6. Feature package structure

Following the existing convention:

```
src/main/kotlin/com/ender/takehome/
├── stripe/
│   ├── StripeApi.kt          # Controllers: cards, payments, webhook
│   ├── StripeModule.kt       # Business logic
│   └── StripeDataAccess.kt   # jOOQ queries for saved_cards, credit_card_payments
```

---

## 7. Security

- **Tenants can only access their own cards.** `savedCard.tenantId` must match the authenticated user's tenant ID.
- **Tenants can only pay their own charges.** `rentCharge → lease → tenantId` must match the authenticated user's tenant ID. Any mismatch returns `403 Forbidden`, not `404` (to avoid leaking IDs).
- **Webhook signature verification.** All webhook calls must pass `Stripe.constructEvent()` with the `STRIPE_WEBHOOK_SECRET`. Requests with invalid signatures return `400` immediately.
- **No raw card data ever touches our API.** Card details flow Stripe.js → Stripe directly. Our API only handles `pm_xxxxx` IDs.

---

## 8. Concurrency and double-payment prevention

Two tenants cannot pay the same charge simultaneously. Before creating a PaymentIntent:

1. Check that no `credit_card_payments` row exists for this `rent_charge_id` with status `PROCESSING` or `SUCCEEDED`.
2. If one exists, return `409 Conflict`.

This check happens inside a database transaction. Combined with Stripe's idempotency keys, this prevents double-charges even under concurrent load.

---

## 9. Dependencies to add

```kotlin
// build.gradle.kts
implementation("com.stripe:stripe-java:26.3.0")
```

New environment variables:
- `STRIPE_SECRET_KEY` — server-side secret key (`sk_test_...`)
- `STRIPE_WEBHOOK_SECRET` — webhook signing secret (`whsec_...`)

---

## 10. Test plan

### Unit tests (MockK)
- `StripeModule`: payment initiation with valid card, rejection when charge belongs to another tenant, rejection when charge already processing, status transition logic
- `StripeModule`: webhook handler routes each event type to the correct state transition

### Integration tests (Testcontainers + WireMock)
- Full card setup flow: `POST /api/cards/setup` → mock Stripe → `POST /api/cards`
- Full payment flow: `POST /api/credit-card-payments` → mock Stripe → simulate webhook → verify rent charge status
- Concurrent payment attempt: two simultaneous requests for the same charge → one 202, one 409
- Ownership enforcement: tenant A cannot pay tenant B's charge

---

## 11. Assumptions and tradeoffs

- **No automatic rent collection.** Tenants initiate payments manually. Automation (e.g. auto-pay on due date) is out of scope for this exercise.
- **Full charge amount only.** Partial payments are not supported. The PaymentIntent is created for the exact `rentCharge.amount`. If partial payments are needed in future, `RentChargeStatus` would need a `PARTIALLY_PAID` state and a `paidAmount` column.
- **No multi-currency.** All amounts are assumed USD. The Stripe API call hardcodes `currency = "usd"`.
- **Lazy Stripe customer creation.** We don't create Stripe Customers for all existing tenants upfront — only when they initiate card setup. This avoids a migration-time API blast.
- **Synchronous webhook processing.** Webhooks are processed in-band in the HTTP handler. For very high volume, these should be enqueued to the existing SQS worker. The architecture supports this migration since the webhook handler would just publish a job instead of calling the module directly.
- **Card deletion does not cancel in-flight payments.** If a card is deleted while a payment is `PROCESSING`, the webhook will still arrive and update status correctly. The `saved_card_id` FK is retained on `credit_card_payments` for audit purposes.

---

## 12. What I'd do differently at production scale

- **Move webhook processing to SQS.** The existing worker infrastructure is perfect for this. Webhook arrives → enqueue event → worker processes idempotently. This decouples Stripe's delivery latency from our response time and handles processing spikes.
- **Distributed idempotency lock.** For very high concurrency, the DB-level check for duplicate in-flight payments should be backed by a Redis lock to eliminate the race window between read and write.
- **Stripe event deduplication.** Stripe can deliver the same webhook event more than once. Store processed `stripe_event_id`s in a table and skip duplicates.
- **Observability.** Add structured logging on all Stripe API calls and webhook events (masked), and emit metrics on payment success/failure rates.
- **Retry budget.** Failed payments should support a tenant-initiated retry, not require PM intervention. The current model supports this — a FAILED payment doesn't block a new `POST /api/credit-card-payments`.
