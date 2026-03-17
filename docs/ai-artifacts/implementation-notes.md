# Implementation Notes — Scratchpad

Running notes captured during implementation. Used to write the README and
"How I Used AI" section at the end. Not a deliverable.

---

## Commit 1 — Migrations

### Pain points
- jOOQ uses DDLDatabase which replays all migration SQL through an H2-based parser
  for code generation. `ALTER TABLE payments DROP CHECK` is MySQL-specific syntax
  that H2 does not understand — caused `jooqCodegen` task to fail.
- Fix: added `parseIgnoreCommentStart` / `parseIgnoreCommentStop` properties to the
  jOOQ config in `build.gradle.kts`, then wrapped the `DROP CHECK` statement in
  `-- [jooq-ignore-start]` / `-- [jooq-ignore-stop]` markers in the migration SQL.
  jOOQ skips the block during codegen; Flyway still executes it against MySQL.

### Decisions made
- Chose unified `payments` table (extending existing) over separate `credit_card_payments`
  table. Tradeoff: simpler ledger queries and one table for all payment history, but
  required the DROP CHECK workaround and leaves nullable Stripe columns on manual payment
  rows. The separate table approach would have avoided this entirely.
- `CARD` added to the `payment_method` CHECK constraint to distinguish card payments
  from manual cash/check payments.
- `stripe_charge_id` added alongside `stripe_payment_intent_id` — needed for refund
  webhook lookup since `charge.refunded` events are keyed by charge ID not PaymentIntent ID.
- `stripe_webhook_events` deduplication table added in the same migration — keeps
  idempotent webhook processing atomic with the schema that needs it.

### What to mention in README
- Setup requires `STRIPE_SECRET_KEY` and `STRIPE_WEBHOOK_SECRET` env vars
- `build.gradle.kts` has `parseIgnoreCommentStart`/`parseIgnoreCommentStop` jOOQ properties —
  added because `ALTER TABLE payments DROP CHECK` is MySQL-specific and jOOQ's H2-based
  DDL parser fails on it during codegen. Migration SQL wraps the statement in
  `-- [jooq-ignore-start]` / `-- [jooq-ignore-stop]` markers so jOOQ skips it.
- Mention in assumptions/tradeoffs: chose unified payments table over separate
  credit_card_payments table. Advantage: single ledger. Disadvantage: required the
  DROP CHECK workaround above — separate table approach would have avoided this entirely.

---

## Commit 2 — Stripe dependency + config + StripeClient interface

### Pain points
- `setOffSession()` in the Stripe SDK — our CLAUDE.md flagged this as needing
  verification. Confirmed via another candidate's working code that `.setOffSession(true)`
  (Boolean) works in this SDK version, not the enum `PaymentIntentCreateParams.OffSession.ONE_OFF`.
  Updated our implementation accordingly.
- `StripeConfig` needs `@ConfigurationProperties` AND `@Configuration` — the `@PostConstruct`
  init method that sets `Stripe.apiKey` only runs if Spring manages the bean, so both
  annotations are required.

### Decisions made
- `StripeClientImpl` wraps all SDK calls in try/catch and rethrows as `StripeException`
  with structured log.error before rethrowing — gives a clean domain exception boundary
  and ensures Stripe errors are logged with context (customer ID, payment method ID, etc.)
- `retrievePaymentMethod` does NOT call `.attach()` — Stripe auto-attaches the PaymentMethod
  to the Customer when the frontend confirms the SetupIntent, because the SetupIntent was
  created with a customer ID. Added a comment in code to prevent future engineers from
  "fixing" this.
- Both interface and implementation live in one file (`StripeClient.kt`) — keeps the
  abstraction and its real implementation together since there is only ever one real impl.

### What to mention in README
- `STRIPE_SECRET_KEY` env var required — set from Stripe dashboard test mode API keys
- `STRIPE_WEBHOOK_SECRET` env var required — obtained by running `stripe listen` CLI command

---

## Commit 3 — StripeModels and StripeDataAccess

### Pain points
- `expMonth` maps to `Byte` and `expYear` maps to `Short` in jOOQ — not both the same
  type. This is because the DB uses `TINYINT` for `exp_month` and `SMALLINT` for
  `exp_year`. The original code used `.toShort()` for both which caused a compile error.
  Had to grep the generated `SavedCards.java` to find the exact types:
  `EXP_MONTH → Byte`, `EXP_YEAR → Short`.

### Decisions made
- `CardPayment` and `SavedCard` models store `expMonth`/`expYear` as `Int` — the
  `Byte`/`Short` conversion only happens at the jOOQ boundary in `StripeDataAccess`,
  keeping the domain model clean and easy to work with.
- `insertCardPayment` sets `recordedBy = "SYSTEM"` to distinguish automated card
  payments from manually recorded payments in the existing `payments` table.
- `findActiveCardPaymentForCharge` checks for `INITIATED`, `PROCESSING`, or `SUCCEEDED`
  statuses — this is the duplicate payment guard that prevents double-charging.

### What to mention in README
- Nothing new for this commit.

---

## Commit 4 — Card management endpoints

### Pain points
*(fill in as you go)*

### Decisions made
*(fill in as you go)*

---

## Commit 5 — Payment initiation

### Pain points
*(fill in as you go)*

### Decisions made
*(fill in as you go)*

---

## Commit 6 — Webhook handler

### Pain points
*(fill in as you go)*

### Decisions made
*(fill in as you go)*

---

## Commit 7 — Refund endpoint

### Pain points
*(fill in as you go)*

### Decisions made
*(fill in as you go)*

---

## Commit 8 — Tests

### Pain points
*(fill in as you go)*

### Decisions made
*(fill in as you go)*

---

## General notes

- jOOQ maps `last_four` (DB column) to `lastFour` (Kotlin field) — NOT `last4`
- `UserPrincipal.current()` is the correct way to get the authenticated user
- `TransactionHelper.executeWithRetry { }` not `@Transactional`
- Ownership violations return 404 not 403
- Payment row inserted as `INITIATED` before Stripe API call
- Stripe `charge.refunded` events use Charge ID not PaymentIntent ID for lookup
