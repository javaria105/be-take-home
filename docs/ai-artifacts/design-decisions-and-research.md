# Design Decisions and Research Notes

This document captures the questions, findings, and design choices made during the
planning phase of the Stripe credit card payment feature. Produced collaboratively
with Claude as part of the AI-assisted implementation process.

---

## 1. Which Stripe integration pattern fits "save card now, charge rent later"?

### Question
The task requires tenants to save multiple cards and pay rent charges using a saved card.
What Stripe API pattern best supports this flow?

### Finding
Stripe offers several integration approaches:

- **Checkout Sessions** — redirects the user to a Stripe-hosted payment page. Simple
  to implement, but card saving is a side effect of checkout rather than an explicit
  first-class operation. Requires frontend redirects and is better suited to e-commerce
  one-off purchases.

- **SetupIntent + PaymentIntent** — API-first. SetupIntent handles secure card collection
  and storage with no charge. PaymentIntent handles the actual charge against a previously
  saved card. This is Stripe's recommended approach for "save now, charge later" flows.

- **Legacy Charge API** — older pattern, does not model payment lifecycle states explicitly.
  Not recommended for new integrations.

### Decision
SetupIntent for card setup, PaymentIntent for charging. Checkout Sessions were ruled out
because the platform is API-only (no frontend redirects), and the task explicitly requires
explicit card management with multiple saved cards per tenant.

---

## 2. Should card payments share the existing payments table or live in a separate table?

### Question
The platform already has a `payments` table for manual (cash/check) payments. Should
Stripe card payments extend that table or live separately?

### Finding
Two valid approaches exist:

**Unified table** — add `provider` (MANUAL/STRIPE) and `status` columns to `payments`.
All payment history lives in one place. Simpler queries, easier reporting, lower
conceptual overhead.

**Separate table** — keep a dedicated `card_payments` table. The argument is that manual
payments are recorded facts (money already received), while card payments have an
in-flight lifecycle with processing, failure, and refund states. Mixing them distorts
both models.

### Decision
Unified table, with `provider` and `status` discriminators. At this scale the ledger
simplicity outweighs schema purity. Manual payments are inserted directly with
`status=SUCCEEDED` and are unaffected. If payment complexity grows significantly
(disputes, chargebacks, partial payments), revisiting a split model would be reasonable. In practice, extending the existing table required a MySQL-specific `DROP CHECK` constraint workaround that jOOQ's DDL parser does not support — a concrete advantage of the separate table approach that became clear during implementation.

---

## 3. How should duplicate payment retries be handled safely?

### Question
Networks fail, clients retry, and users double-click. How do we prevent a tenant from
being charged twice for the same rent charge?

### Finding
Two complementary mechanisms are needed:

- **DB-level uniqueness** — a unique constraint on `(rent_charge_id, provider=STRIPE)`
  for in-flight or succeeded payments prevents a second payment record from being
  created for the same charge.

- **Stripe idempotency keys** — passing a stable idempotency key derived from
  `rentChargeId + tenantId` to Stripe ensures that even if our server calls Stripe
  twice, Stripe treats it as one operation.

Neither alone is sufficient. The DB check stops duplicate records before hitting Stripe.
The Stripe key protects against the race window where two requests pass the DB check
simultaneously.

### Decision
Both mechanisms are used together. The API returns `409 Conflict` if a PROCESSING or
SUCCEEDED payment already exists for the rent charge.

---

## 4. Should payment state be updated synchronously or via webhooks?

### Question
When a PaymentIntent is created with `confirm: true`, Stripe sometimes returns a
synchronous success. Is that enough, or do we also need webhook handling?

### Finding
Synchronous responses are useful for immediate feedback but are not a reliable final
source of truth. Stripe emits later events for:

- delayed confirmation outcomes
- payment failures that surface after the initial response
- cancellations
- refunds (which always arrive asynchronously)

Webhook handlers must be idempotent and handle replay and out-of-order delivery.
Transition guards (refusing to regress a terminal state) are essential.

### Decision
Both. The synchronous response updates local state immediately for fast feedback.
Webhooks reconcile the final state and handle refunds. The webhook handler is the
authoritative source for terminal transitions.

---

## 5. How should refund webhook events be matched to local payment records?

### Question
When a `charge.refunded` webhook arrives, how do we find the corresponding local
payment record to update?

### Finding
This is a practical Stripe gotcha. Payment result events (`payment_intent.succeeded`,
`payment_intent.payment_failed`) are keyed by PaymentIntent ID (`pi_xxxxx`). Refund
events (`charge.refunded`) are keyed by Stripe Charge ID (`ch_xxxxx`) — a different
identifier that is only available after the PaymentIntent succeeds.

If the `stripe_charge_id` is not stored when the payment succeeds, refund reconciliation
will fail to find the payment record.

### Decision
Store `stripe_charge_id` on the payments row when the `payment_intent.succeeded` webhook
arrives (Stripe includes the charge ID in the success event). The webhook handler uses
two lookup paths: by `stripe_payment_intent_id` for payment events, and by
`stripe_charge_id` for refund events.

---

## 6. Should ownership violations return 403 or 404?

### Question
If a tenant tries to pay a rent charge that belongs to another tenant, should the API
return `403 Forbidden` or `404 Not Found`?

### Finding
Returning `403` confirms to the caller that the resource exists but they are not
allowed to access it. This leaks information — a probing tenant can enumerate charge
IDs to discover which ones exist in the system.

Returning `404` reveals nothing. The tenant learns only that no such resource is
accessible to them, which is the same response they would get for a genuinely
non-existent ID.

### Decision
Return `404 Not Found` for ownership violations. Security-sensitive APIs should not
distinguish between "does not exist" and "exists but you cannot access it."

---

## 7. Should the Stripe SDK be called directly from business logic?

### Question
Is it acceptable to call Stripe SDK static methods directly from `StripeModule`, or
should the SDK be wrapped?

### Finding
Calling the Stripe SDK directly from business logic creates two problems:

- Unit tests require real API keys or complex static mocking, which is fragile with
  Kotlin + MockK against Java static methods.
- Upgrading the Stripe SDK or switching payment providers requires changes throughout
  the business layer.

A `StripeClient` interface wrapping all SDK calls solves both: tests inject a mock
implementation, and the real implementation is isolated to one class.

### Decision
All Stripe SDK calls go through a `StripeClient` interface. The real implementation
lives in `config/`. Business logic depends only on the interface, never on Stripe
classes directly.

---

## 8. Should Stripe Customers be created eagerly or lazily?

### Question
Should a Stripe Customer be created for every tenant at registration time, or only
when they first add a card?

### Finding
Eager creation would create Stripe Customer records for tenants who never use card
payments — most tenants in a property management platform may pay by check indefinitely.
This wastes Stripe API quota and creates stale customer records.

Lazy creation only creates a Customer when a tenant initiates their first SetupIntent.
The `stripe_customer_id` column being NULL is a clean signal that the tenant has not
yet been onboarded to Stripe.

### Decision
Lazy creation. The `stripe_customer_id` column on `tenants` is nullable. Customer
creation is triggered on the first `POST /api/cards/setup` call and is idempotent —
if the column is already populated, the existing ID is reused.

---

## 9. Should the payment row be created before or after calling Stripe?

### Question
When a tenant initiates a card payment, at what point should the local `payments` row
be inserted — before the Stripe API call, or after it succeeds?

### Finding
Inserting after Stripe succeeds means that if the server crashes, the network times out,
or an exception is thrown mid-request, no local record exists. The payment attempt is
invisible to the system — there is nothing to debug, audit, or reconcile.

Inserting before Stripe is called guarantees a local record of every attempt regardless
of what happens to the outbound request. The row starts in status `INITIATED`. If
Stripe succeeds, the row transitions to `PROCESSING`. If Stripe throws, the catch block
immediately transitions the row to `FAILED`. A row must never be left stranded in
`INITIATED` — that is a bug, not an expected state.

### Decision
Insert the payment row as `INITIATED` before calling Stripe. The Stripe call is wrapped
in try/catch. On any Stripe exception, the row transitions to `FAILED` before the error
is returned to the caller. This guarantees the audit trail is complete and no payment
attempt is invisible to the system.

---

## 10. How should duplicate Stripe webhook deliveries be handled?

### Question
Stripe guarantees at-least-once webhook delivery — the same event can arrive more than
once. How do we prevent processing the same event twice?

### Finding
Two approaches exist:

**Transition guards** — check if the payment is already in a terminal state before
applying the transition. If a `payment_intent.succeeded` arrives for a payment already
in `SUCCEEDED`, skip the update. Simple, but relies on state equality checks and can
still have edge cases with partial processing.

**Deduplication table** — store every processed Stripe event ID (`evt_xxx`) in a
`stripe_webhook_events` table. Before processing any event, check if the ID exists. If
it does, return `200 OK` immediately. If not, process then insert. The unique constraint
on `stripe_event_id` handles the race condition where two duplicate deliveries arrive
simultaneously — the second insert fails, is caught, and is treated as a silent no-op.

Both approaches are complementary. The deduplication table is the primary guard; 
transition guards are a secondary safety net for any edge cases that slip through.

### Decision
Both mechanisms are used. The `stripe_webhook_events` table is the explicit primary
deduplication layer. Transition guards in the status update logic provide a secondary
safety net. Always return `200 OK` for duplicates — returning non-2xx causes Stripe to
keep retrying, making the problem worse.

---

## 11. Should indexes be included in the migration SQL or added later?

### Question
Is it worth adding explicit indexes to the Flyway migration files, or should that be
left as a future optimization?

### Finding
Indexes added in the migration are present from day one in every environment —
development, CI, staging, and production. Indexes added "later" often mean they are
missing in production until a performance incident surfaces the gap.

The queries that need indexes are predictable from the schema design:
- Listing a tenant's saved cards: `WHERE tenant_id = ?` on `saved_cards`
- Webhook handler looking up a payment by PaymentIntent ID: `WHERE stripe_payment_intent_id = ?`
- Webhook handler looking up a payment by Charge ID for refund events: `WHERE stripe_charge_id = ?`
- Checking for duplicate payments on a rent charge: `WHERE rent_charge_id = ? AND provider = 'STRIPE'`

Without these, each query is a full table scan. At 10,000 tenants with 3 cards each,
listing cards is scanning 30,000 rows per request.

### Decision
Indexes are included in the migration SQL alongside the table definitions. Each index
has a comment explaining which query it serves. This makes the performance reasoning
explicit and ensures indexes exist from the first deployment.
