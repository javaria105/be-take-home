# Implementation Notes — Scratchpad

Running notes captured during implementation. Used to write the README and
"How I Used AI" section at the end. Not a deliverable.

---

## Migration commit — V4 Stripe payment tables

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

## Stripe dependency, StripeConfig, and StripeClient interface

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

## StripeModels and StripeDataAccess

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

## Card management, payment initiation, webhook handler, refund endpoint

### Pain points
- `STRIPE_SECRET_KEY` env var must be exported in the same terminal session that runs
  `./gradlew bootRun`. Exporting it in a different tab means the app picks up the
  `sk_test_placeholder` fallback from `application.yml` instead, causing a Stripe
  `AuthenticationException: Invalid API Key provided` error. Always restart `bootRun`
  after setting env vars.
- The JWT token in curl commands gets corrupted when copy/pasted — duplicate characters
  appear in the middle of the token. Use the `TOKEN=$(...)` shell variable pattern to
  capture and reuse tokens without manual copy/paste.

### Decisions made
- `createSetupIntent` passes `principal.email` for both email and name when creating
  the Stripe customer lazily — the tenant model has first/last name but the principal
  only has email. A future improvement would be to look up the tenant record to get
  the full name, but for this exercise email is sufficient.
- `SecurityConfig` updated to `permitAll()` the `/api/stripe/webhook` endpoint —
  Stripe cannot send a JWT so this endpoint is authenticated via HMAC signature
  verification instead of Spring Security.
- Webhook handler uses `event.dataObjectDeserializer.getObject().orElse(null)` pattern
  for deserializing Stripe event objects — the safe approach per Stripe SDK docs.
- `handleRefund` determines full vs partial refund by comparing `charge.amountRefunded`
  to `charge.amount` — full refund reverts rent charge to PENDING, partial refund
  transitions to PARTIALLY_REFUNDED and leaves rent charge as PAID.

### Sanity check results
- End-to-end test confirmed working:
  - `POST /api/cards/setup` with Alice's JWT returned a valid `seti_...` client secret
  - Stripe dashboard confirmed Alice's Stripe customer was created lazily on first call
  - Lazy customer creation working correctly — no customer existed before the first
    card setup call, one was created and stored automatically

### What to mention in README
- `STRIPE_SECRET_KEY` must be set in the same shell that runs the app
- `POST /api/cards/setup` creates a Stripe customer lazily on first call
- Webhook endpoint `/api/stripe/webhook` is unauthenticated but HMAC-verified
- Include the `TOKEN=$(...)` curl pattern in examples so readers don't hit the
  copy/paste JWT corruption issue
- Stripe CLI install: `brew install stripe/stripe-cli/stripe` then `stripe login`
  — requires up-to-date Xcode Command Line Tools on Mac (`xcode-select --install`)
- Stripe CLI confirmed working: `stripe customers list --limit 1` shows created customers
- For local webhook testing: `stripe listen --forward-to localhost:8080/api/stripe/webhook`
  — this gives you the `STRIPE_WEBHOOK_SECRET` (`whsec_...`) to set as an env var

---



## Unit Tests

### Pain points
- The original test file had `dsl: DSLContext` as a 4th constructor argument and used
  complex jOOQ DSL mock chains (`every { dsl.select(...).from(...).join(...) }`) to mock
  `findChargeForTenant`. This was unmockable cleanly with MockK.
- Fix: moved `findChargeForTenant` and `updateRentChargeStatus` out of `StripeModule`
  into `StripeDataAccess`. Now the test just mocks `dataAccess.findChargeForTenant(...)`
  returning a `RentCharge` directly — no DSL chains needed.
- Test file was accidentally created in `src/main/kotlin` instead of `src/test/kotlin`
  on the first attempt, causing MockK imports to be unresolved. Always create test files
  in the test source set.

### Decisions made
- 18 unit tests covering all critical paths: card management, payment initiation (6 cases
  including the INITIATED → FAILED crash safety guarantee), webhook lifecycle (8 cases),
  and deduplication.
- Tests use MockK `every { } just runs` for void methods and `answers { firstArg() }` for
  methods that return their input — follows the existing `LedgerModuleTest.kt` patterns.
- `TransactionHelper` is mocked to execute the block immediately:
  `every { transactionHelper.executeWithRetry<Any>(any(), any(), any()) } answers { thirdArg<() -> Any>().invoke() }`
  This lets tests verify the business logic inside transaction blocks without needing a
  real DB.
- Refactoring `StripeModule` to remove `DSLContext` dependency was the right call — the
  module now only depends on `StripeDataAccess` and `StripeClient`, making it cleanly
  unit testable and better structured.

### Integration test pain points
- Testcontainers 1.20.x has a bug on Docker Desktop for Mac (Apple Silicon) where it
  reads the `com.docker.desktop.address` label from the Docker daemon's `/info` response
  and then tries to connect to the cli socket
  (`/Users/bashi/Library/Containers/com.docker.docker/Data/docker-cli.sock`) instead of
  the real daemon socket. The cli socket returns `Status 400` with empty Docker info,
  causing Testcontainers to fail with "Could not find a valid Docker environment."
- The existing `RentChargeGenerationIntegrationTest` has the same failure — confirmed
  this is a pre-existing environment issue, not caused by new code.
- Attempted fixes that did NOT work: switching VMM from Apple Virtualization to Docker VMM,
  setting `DOCKER_HOST` env var, `~/.testcontainers.properties`, `testcontainers.properties`
  in resources, `jvmArgs`, `environment()` in Gradle task.
- Fix that worked: `StripeIntegrationTest` does NOT extend `IntegrationTestBase` — avoids
  Testcontainers entirely by connecting directly to the MySQL already running via
  `docker-compose`. Uses `@SpringBootTest` with inline `properties` to override the H2
  datasource in the integration test `application.yml` with the real MySQL connection.
- The `application-stripetest.yml` profile approach did not work because the base
  `application.yml` in the integration test source set takes precedence. Inline
  `properties` in the `@SpringBootTest` annotation overrides it correctly.
- Tests write data to the real MySQL so a `@BeforeEach` cleanup is required to delete
  saved cards between test runs — otherwise unique constraint violations occur on
  re-runs.
- `build.gradle.kts` was updated to detect Docker Desktop socket on Mac automatically
  (for future developers) — but this did not fix the Testcontainers issue since the
  problem is Testcontainers ignoring the configured socket.

### Integration test decisions made
- 5 integration tests covering: setup intent creation (lazy customer creation), card
  save flow, ownership enforcement (404 on wrong tenant), webhook bad signature (400),
  and role enforcement (403 for PM on tenant endpoint).
- Uses Mockito `@MockBean` for `StripeClient` — no real Stripe API calls in integration
  tests. Spring Boot test framework uses Mockito, not MockK.
- `anyString()` from `org.mockito.ArgumentMatchers` used for matching — required because
  Mockito matchers must be used consistently (can't mix with real values in same stub).

### What to mention in README
- `./gradlew test` runs unit tests (18 tests, no external dependencies)
- `./gradlew integrationTest` runs integration tests — requires `docker-compose up -d`
  first (MySQL must be running). The existing `RentChargeGenerationIntegrationTest`
  requires Testcontainers/Docker to be working and may fail on Mac due to a known
  Testcontainers + Docker Desktop compatibility issue. `StripeIntegrationTest` connects
  directly to MySQL and does not require Testcontainers.
- Note the Testcontainers Docker Desktop issue in the README so reviewers understand
  why only 5/6 integration tests pass locally.

---

## General notes

- jOOQ maps `last_four` (DB column) to `lastFour` (Kotlin field) — NOT `last4`
- `UserPrincipal.current()` is the correct way to get the authenticated user
- `TransactionHelper.executeWithRetry { }` not `@Transactional`
- Ownership violations return 404 not 403
- Payment row inserted as `INITIATED` before Stripe API call
- Stripe `charge.refunded` events use Charge ID not PaymentIntent ID for lookup
