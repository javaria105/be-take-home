# Stripe credit card rent payments — design document

**Author:** Javaria Sarwar
**Date:** 2026-03-13  
**Status:** Pre-implementation

---

## 1. Overview

This document covers the design for adding credit card rent payments via Stripe to the Ender property management platform. The existing system records offline payments (cash, check) via a PM-only `POST /api/payments` endpoint. This feature adds a self-service tenant-facing flow: tenants save cards via Stripe, then pay rent charges directly through the API.

This document is an AI artifact — it was produced collaboratively with Claude as part of the implementation process, and is included as a deliverable per the assignment brief.

---

## 2. Approach considered: Checkout Sessions vs PaymentIntents

Two Stripe integration approaches were evaluated before settling on the design below.

### Option A — Stripe Checkout Sessions (rejected)

Checkout Sessions redirect the user to a Stripe-hosted payment page. The flow is:
1. Server creates a Checkout Session with amount and metadata
2. User is redirected to Stripe's hosted URL to enter card details
3. Stripe redirects back on completion
4. Webhook fires `checkout.session.completed`

**Pros:** Less code, Stripe handles the payment UI, card saving is a checkbox option.

**Cons:**
- Requires a frontend redirect flow — not suitable for a pure API backend
- Card management is implicit (saved as a side effect of checkout), not explicit
- No support for the "save card now, pay later" pattern the task requires
- Tenants are already authenticated in the platform — redirecting them out to Stripe is poor UX for a property management context

### Option B — SetupIntents + PaymentIntents (chosen)

An API-first approach with explicit card management:
- `SetupIntent` for securely collecting and storing a card (no charge)
- `PaymentIntent` for charging a previously saved card

**Why this is the right choice for this platform:**
- The task explicitly requires tenants to have multiple saved cards they can reuse across charges
- SetupIntents are Stripe's recommended approach for "save now, charge later" flows
- The entire interaction stays within the API — no redirects, no hosted pages
- Payment lifecycle is fully observable and controllable server-side
- Aligns with how a production property management platform would work (tenants pay monthly rent from a saved card, not re-entering card details each time)

---

## 3. Key decisions

### 3.1 SetupIntent for card storage

Stripe's recommended flow for saving a card for future use is:
1. Create a `SetupIntent` on the server
2. Return the `client_secret` to the client
3. Client uses Stripe.js to collect card details and confirm the SetupIntent
4. Stripe calls our webhook with `setup_intent.succeeded`
5. We persist the resulting `PaymentMethod` ID against the tenant

We do **not** accept raw card numbers. We never store PAN data. Our DB only stores the Stripe `pm_xxxxx` ID, card brand, last4, and expiry.

### 3.2 PaymentIntent for charging

When a tenant pays a rent charge:
1. We insert a `payments` row with `provider=STRIPE` and `status=INITIATED` — before calling Stripe, so a local record always exists even if the network fails
2. We create a `PaymentIntent` with `confirm: true` and the tenant's `customer_id` + `payment_method`
3. On success, we update the row to `status=PROCESSING` with the `stripe_payment_intent_id`
4. On any Stripe exception, we immediately update the row to `status=FAILED` — it must never be left stranded in `INITIATED`
5. Stripe calls our webhook with `payment_intent.succeeded` or `payment_intent.payment_failed`
6. We update the payment status and (on success) mark the `RentCharge` as `PAID`

The charge status update is **asynchronous via webhook**, not synchronous. Card payments can take seconds to confirm and we must not block or assume success.

### 3.3 Idempotency

All Stripe API calls include an `Idempotency-Key` header derived from a stable identifier (e.g. `"pay-${rentChargeId}-${tenantId}"`). This prevents double-charges if a request is retried due to a network timeout.

### 3.4 Stripe customer per tenant

Each tenant gets a Stripe `Customer` object created lazily on first card setup. The `customer_id` (`cus_xxxxx`) is stored on the `tenants` table. This is required for saving payment methods and enables future features (e.g. automatic rent collection).

### 3.5 StripeClient wrapper interface

Rather than calling Stripe SDK static methods directly from `StripeModule`, all Stripe API calls are wrapped behind a `StripeClient` interface. The real implementation calls the Stripe SDK; tests inject a mock. This makes the business logic fully unit-testable without network calls or real API keys.

---

## 4. Data model

### 4.1 New column: `tenants.stripe_customer_id`

```sql
ALTER TABLE tenants ADD COLUMN stripe_customer_id VARCHAR(255) NULL;
```

Populated lazily when the tenant initiates their first card setup.

### 4.2 New table: `saved_cards`

```sql
CREATE TABLE saved_cards (
    id                           BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id                    BIGINT        NOT NULL,
    stripe_payment_method_id     VARCHAR(255)  NOT NULL UNIQUE,
    card_brand                   VARCHAR(50)   NOT NULL,
    last_four                    CHAR(4)       NOT NULL,
    exp_month                    TINYINT       NOT NULL,
    exp_year                     SMALLINT      NOT NULL,
    is_default                   BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at                   DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_saved_cards_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id)
);
```

No raw card numbers. The `stripe_payment_method_id` is the only reference needed to charge.

### 4.3 Extend existing `payments` table (unified ledger)

Rather than creating a separate `credit_card_payments` table, the existing `payments` table is extended with a `provider` discriminator and Stripe-specific columns. A payment is a payment regardless of how it was made — keeping everything in one table simplifies queries, keeps the ledger unified, and makes adding future payment providers (ACH, BNPL) a simple enum addition.

```sql
ALTER TABLE payments
    ADD COLUMN provider                  VARCHAR(20)   NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN status                    VARCHAR(50)   NOT NULL DEFAULT 'SUCCEEDED',  -- INITIATED for new card payments; SUCCEEDED default preserves existing manual payment rows
    ADD COLUMN stripe_payment_intent_id  VARCHAR(255)  NULL UNIQUE,
    ADD COLUMN stripe_charge_id          VARCHAR(255)  NULL UNIQUE,
    ADD COLUMN stripe_refund_id          VARCHAR(255)  NULL,
    ADD COLUMN saved_card_id             BIGINT        NULL,
    ADD COLUMN failure_code              VARCHAR(255)  NULL,
    ADD COLUMN failure_message           VARCHAR(1000) NULL,
    ADD CONSTRAINT fk_payments_saved_card FOREIGN KEY (saved_card_id) REFERENCES saved_cards(id);
```

**How the two payment types use these columns:**

| Column | Manual payment | Card payment |
|---|---|---|
| `provider` | `MANUAL` | `STRIPE` |
| `status` | `SUCCEEDED` (always) | Full lifecycle |
| `stripe_payment_intent_id` | NULL | `pi_xxxxx` |
| `saved_card_id` | NULL | FK to saved_cards |
| `stripe_charge_id` | NULL | Stored on SUCCEEDED, used for refund webhook lookup |
| `failure_code` | NULL | Set on FAILED |
| `payment_method` | CASH / CHECK / OTHER | CARD |

Manual payments remain unchanged from the existing flow — they are inserted directly with `status=SUCCEEDED`. Card payments enter at `status=PROCESSING` and transition via webhooks.

**New table: `stripe_webhook_events` (deduplication)**

Stripe guarantees at-least-once webhook delivery — the same event can arrive more than once. Without deduplication, a duplicate `payment_intent.succeeded` could mark a payment succeeded twice or double-update a rent charge.

```sql
CREATE TABLE stripe_webhook_events (
    id              BIGINT        AUTO_INCREMENT PRIMARY KEY,
    stripe_event_id VARCHAR(255)  NOT NULL UNIQUE,
    event_type      VARCHAR(100)  NOT NULL,
    processed_at    DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
```

Before processing any webhook event, check if `stripe_event_id` already exists. If it does, return `200 OK` immediately without reprocessing. If not, process the event then insert the record. The unique constraint on `stripe_event_id` handles the race condition where two duplicate deliveries arrive simultaneously — the second insert fails, is caught, and is treated as a silent no-op. Always return `200` for duplicates so Stripe stops retrying.

**Indexes for query performance at scale:**

```sql
-- Listing a tenant's saved cards (called on every payment page load)
CREATE INDEX idx_saved_cards_tenant_id
    ON saved_cards(tenant_id);

-- Webhook handler and status checks: lookup payment by rent charge
CREATE INDEX idx_payments_rent_charge_stripe
    ON payments(rent_charge_id, provider);

-- Webhook handler: lookup by Stripe PaymentIntent ID
CREATE INDEX idx_payments_stripe_pi_id
    ON payments(stripe_payment_intent_id);

-- Webhook handler: lookup by Stripe Charge ID for refund events
CREATE INDEX idx_payments_stripe_charge_id
    ON payments(stripe_charge_id);

-- Webhook deduplication check (covered by UNIQUE constraint — no extra index needed)
```

Without the `saved_cards` index, listing cards for a tenant is a full table scan. At 10,000 tenants with 3 cards each that is 30,000 rows scanned per request. The index makes it a single lookup regardless of table size.

**Counterargument considered:** Keeping a separate `card_payments` table was also evaluated. The argument for separation is that offline payments are recorded facts (money already received), while card payments have an in-flight lifecycle — merging them into one table either overcomplicates manual payments or under-models card payments. This is a legitimate tradeoff. The unified approach was chosen here because the ledger simplicity and single query surface outweigh the schema purity argument at this scale. If payment provider complexity grows (partial payments, disputes, chargebacks), revisiting a split model would be reasonable.

---

## 5. Payment status lifecycle

```
INITIATED → PROCESSING → SUCCEEDED → REFUNDED
                                   ↘ PARTIALLY_REFUNDED
                       ↘ FAILED
```

| Status | Meaning |
|---|---|
| `INITIATED` | Payment row inserted before calling Stripe — ensures a local record always exists even if the Stripe API call never completes or the server crashes mid-request |
| `PROCESSING` | Stripe accepted the PaymentIntent; awaiting async webhook confirmation |
| `SUCCEEDED` | Stripe confirmed payment; rent charge marked PAID |
| `FAILED` | Stripe declined or error; rent charge remains PENDING |
| `REFUNDED` | Full refund issued via Stripe; rent charge reverts to PENDING |
| `PARTIALLY_REFUNDED` | Partial refund issued; rent charge remains PAID |

**Why `INITIATED` matters:** The payment row is created with status `INITIATED` before the Stripe API call is made. If the Stripe call succeeds, the row transitions to `PROCESSING`. If the Stripe call throws, the row is immediately transitioned to `FAILED` — it must never be left stranded in `INITIATED`. This guarantees a local audit record of every payment attempt regardless of what happens to the network request.

A note on `REQUIRES_ACTION`: Stripe may return this status for cards requiring 3D Secure authentication. In this implementation the PaymentIntent is created with `off_session: false` and the client is expected to handle the action using the `client_secret` returned in the payment response. The payment remains in `PROCESSING` on our side until the webhook confirms the final outcome.

Transitions to terminal states (`SUCCEEDED`, `FAILED`, `REFUNDED`) are driven by Stripe webhooks. Transition guards prevent a webhook from regressing an already-settled state — a duplicate `payment_intent.succeeded` delivery on an already-`SUCCEEDED` payment is a no-op.

---

## 6. API design

### 6.1 Card management (tenant-only)

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/cards/setup` | Create a SetupIntent; returns `client_secret` for Stripe.js |
| `POST` | `/api/cards` | Save a confirmed card after Stripe.js confirms the SetupIntent |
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

### 6.2 Credit card payments (tenant-only for payments, PM-only for refunds)

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/credit-card-payments` | Initiate a payment for a rent charge (tenant) |
| `GET` | `/api/credit-card-payments?rentChargeId={id}` | Get payment history for a charge |
| `POST` | `/api/credit-card-payments/{id}/refund` | Issue a full refund for a succeeded payment (PM only) |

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

Returns `202 Accepted` because the payment is not complete — it is processing. `201 Created` would imply the resource is in its final state, which it is not.

**`POST /api/credit-card-payments/{id}/refund` response (200 OK):**
```json
{
  "id": 7,
  "status": "REFUNDED",
  "stripeRefundId": "re_xxxxx"
}
```

The refund endpoint is PM-only. It calls the Stripe Refunds API, stores the `stripeRefundId`, and the resulting `charge.refunded` webhook transitions the payment to `REFUNDED` and reverts the rent charge to `PENDING`. This allows property managers to handle disputes and corrections from within the platform without needing Stripe dashboard access.

### 6.3 Stripe webhook

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/stripe/webhook` | Receives Stripe events; signature-verified |

Handled events:
- `setup_intent.succeeded` — attach PaymentMethod to Customer
- `payment_intent.succeeded` — mark payment SUCCEEDED, mark rent charge PAID
- `payment_intent.payment_failed` — mark payment FAILED with failure code/message
- `payment_intent.canceled` — mark payment FAILED
- `charge.refunded` — mark payment REFUNDED (full) or PARTIALLY_REFUNDED (partial); full refund reverts rent charge to PENDING

Unrecognised events return `200 OK` immediately (Stripe requires 2xx or it retries).

**Dual lookup strategy for webhooks:** Payment result events (`payment_intent.succeeded`, `payment_intent.payment_failed`) are keyed by PaymentIntent ID. Refund events (`charge.refunded`) are keyed by Stripe Charge ID — not PaymentIntent ID. This means the webhook handler needs two lookup paths: one by `stripe_payment_intent_id` and one by `stripe_charge_id`. The `stripe_charge_id` should be stored on the payments row when the PaymentIntent succeeds (Stripe includes it in the success event). Without this, refund reconciliation will fail to find the payment record.

---

## 7. Feature package structure

Following the existing `leasing/`, `ledger/` convention:

```
src/main/kotlin/com/ender/takehome/
├── stripe/
│   ├── StripeApi.kt          # Controllers: cards, payments, webhook
│   ├── StripeModule.kt       # Business logic
│   └── StripeDataAccess.kt   # jOOQ queries for saved_cards, payments (stripe provider)
├── config/
│   ├── StripeConfig.kt       # SDK init, key validation
│   └── StripeClient.kt       # Interface + real implementation wrapping Stripe SDK
```

---

## 8. Security

- **Tenants can only access their own cards.** `savedCard.tenantId` must match the authenticated user's tenant ID.
- **Tenants can only pay their own charges.** `rentCharge → lease → tenantId` must match the authenticated user's tenant ID. Any mismatch returns `404 Not Found` — not `403 Forbidden` — to avoid leaking the existence of other tenants' charges. A tenant who probes IDs they don't own should learn nothing.
- **Webhook signature verification.** All webhook calls must pass `Stripe.constructEvent()` with the `STRIPE_WEBHOOK_SECRET`. Requests with invalid signatures return `400` immediately.
- **No raw card data ever touches our API.** Card details flow Stripe.js → Stripe directly. Our API only handles `pm_xxxxx` IDs.

---

## 9. Concurrency and double-payment prevention

Before creating a PaymentIntent, check that no `payments` row exists for this `rent_charge_id` with `provider=STRIPE` and `status` of `PROCESSING` or `SUCCEEDED`. If one exists, return `409 Conflict`.

This check runs inside a database transaction. Combined with Stripe's idempotency keys, this prevents double-charges under concurrent load.

---

## 10. Webhook scaling analysis

At scale, webhook volume is bounded by payment volume:

| DAU making payments | Max events/sec (÷ 86,400) |
|---|---|
| 100,000 | ~1.2 /sec |
| 1,000,000 | ~12 /sec |
| 10,000,000 | ~116 /sec |

At up to ~116 events/sec with ~10ms processing time per event, a single auto-scaling service handles the load comfortably with headroom. This justifies starting with a simple synchronous webhook handler.

**Migration path as volume grows:** Stripe supports forwarding events directly to AWS EventBridge, which can route to an SQS queue. The existing SQS worker infrastructure in this codebase is a natural fit — the webhook handler would simply enqueue a job instead of processing inline, with zero changes to the handler logic itself. No throw-away work: the current implementation is a clean stepping stone to the async architecture.

---

## 11. Dependencies to add

```kotlin
// build.gradle.kts
implementation("com.stripe:stripe-java:26.3.0")
```

New environment variables:
- `STRIPE_SECRET_KEY` — server-side secret key (`sk_test_...`)
- `STRIPE_WEBHOOK_SECRET` — webhook signing secret (`whsec_...`)

---

## 12. Test plan

### Unit tests (MockK)
- `StripeModule`: payment initiation with valid card, rejection when charge belongs to another tenant, rejection when charge already processing, status transition logic
- `StripeModule`: webhook handler routes each event type to the correct state transition
- All Stripe SDK calls are mocked via the `StripeClient` interface — no network calls, no real API keys required

### Integration tests (Testcontainers + WireMock)
- Full card setup flow: `POST /api/cards/setup` → mock Stripe → `POST /api/cards`
- Full payment flow: `POST /api/credit-card-payments` → mock Stripe → simulate webhook → verify rent charge status
- Concurrent payment attempt: two simultaneous requests for the same charge → one 202, one 409
- Ownership enforcement: tenant A cannot pay tenant B's charge

---

## 13. Assumptions and tradeoffs

- **No automatic rent collection.** Tenants initiate payments manually. Automation (auto-pay on due date) is out of scope.
- **Full charge amount only.** Partial payments are not supported. The PaymentIntent is created for the exact `rentCharge.amount`. Partial payments would require a `PARTIALLY_PAID` status and a `paidAmount` column.
- **No multi-currency.** All amounts are assumed USD.
- **Lazy Stripe customer creation.** We don't create Stripe Customers for all existing tenants upfront — only when they initiate card setup. This avoids a migration-time API blast.
- **Synchronous webhook processing.** Webhooks are processed in-band. See section 10 for the migration path to async via SQS as volume grows.
- **Card deletion does not cancel in-flight payments.** If a card is deleted while a payment is `PROCESSING`, the webhook will still arrive and update status correctly. The `saved_card_id` FK is retained on the `payments` row for audit purposes.

---

## 14. What I'd do differently at production scale

- **Move webhook processing to SQS** using Stripe's EventBridge integration. The existing worker infrastructure makes this a natural migration.
- **Distributed idempotency lock** via Redis to close the race window between the duplicate-payment read and write under very high concurrency.
- **Stripe event deduplication** is already implemented via the `stripe_webhook_events` table (see section 4.3). At higher scale, consider pruning old processed event records to keep the table lean.
- **Observability.** Structured logging on all Stripe API calls and webhook events (masked), plus metrics on payment success/failure rates and webhook processing latency.
- **Tenant-initiated retry.** Failed payments should support a retry without PM intervention. The current model supports this — a `FAILED` payment does not block a new `POST /api/credit-card-payments`.
