# Property Management Platform — Backend Take-Home

A simplified property management API built with Kotlin + Spring Boot. This repo extends the starter with a full Stripe credit card payment integration for rent payments.

## What's Included

This repo contains a working property management platform with:

- **Entities**: Property managers, properties, units, tenants, leases, rent charges, manual (offline) payments, and credit card payments
- **REST API**: Full CRUD for all entities with pagination and role-based access control
- **Authentication**: JWT-based auth with login endpoint, two roles (TENANT, PROPERTY_MANAGER)
- **Database**: MySQL 8 with Flyway migrations and seed data
- **S3 Integration**: File storage service wired to LocalStack S3
- **SQS Background Worker**: Polling-based job processor with an example job (rent charge generation)
- **Stripe Integration**: Full credit card payment flow — card management, payment initiation, webhook lifecycle, and refunds
- **Tests**: 18 unit tests (MockK), 5 integration tests (MockMvc + real MySQL)

## Prerequisites

- JDK 17+
- Docker and Docker Compose
- A Stripe account (free, test mode only) — [stripe.com/register](https://stripe.com/register)
- Stripe CLI (for local webhook testing) — `brew install stripe/stripe-cli/stripe`

## Setup

### 1. Environment Variables

The Stripe integration requires two environment variables. Set these in the same terminal session where you run `./gradlew bootRun`:

```bash
export STRIPE_SECRET_KEY=sk_test_...     # From Stripe Dashboard → Developers → API keys
export STRIPE_WEBHOOK_SECRET=whsec_...   # From running: stripe listen (see below)
```

> **Important**: These must be set in the same terminal session as `bootRun`. If you set them in a different tab, the app will fall back to the placeholder values in `application.yml` and Stripe calls will fail with an authentication error.

### 2. Stripe CLI Setup (for webhook testing)

```bash
# Install (requires up-to-date Xcode Command Line Tools on Mac)
xcode-select --install   # if needed
brew install stripe/stripe-cli/stripe

# Authenticate
stripe login

# Forward webhooks to local server (run in a separate terminal)
stripe listen --forward-to localhost:8080/api/stripe/webhook
```

The `stripe listen` command prints a webhook signing secret (`whsec_...`) — use this as `STRIPE_WEBHOOK_SECRET`.

### 3. Start Infrastructure and Run

```bash
# Start MySQL and LocalStack
docker-compose up -d

# Run the API server (with Stripe env vars set)
STRIPE_SECRET_KEY=sk_test_... STRIPE_WEBHOOK_SECRET=whsec_... ./gradlew bootRun

# Run the background worker (optional, in a separate terminal)
./gradlew bootRun --args='--worker.enabled=true'

# Run unit tests (no external dependencies)
./gradlew test

# Run integration tests (requires docker-compose up -d)
./gradlew integrationTest

# Run both
./gradlew test integrationTest
```

> **Note on integration tests**: The existing `RentChargeGenerationIntegrationTest` uses Testcontainers and may fail on Mac due to a known Testcontainers + Docker Desktop compatibility issue. The new `StripeIntegrationTest` connects directly to the running MySQL instance and does not use Testcontainers — it passes reliably.

The API starts on `http://localhost:8080`.

## Authentication

All API endpoints (except `/api/auth/**` and `/api/stripe/webhook`) require a valid JWT token.

### Login

```bash
# Login as property manager
curl -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email": "admin@greenfieldproperties.com", "password": "password"}'

# Login as tenant
curl -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email": "alice.johnson@email.com", "password": "password"}'
```

Response:
```json
{
  "token": "eyJhbGciOiJIUzUxMiJ9...",
  "userId": 1,
  "email": "admin@greenfieldproperties.com",
  "role": "PROPERTY_MANAGER"
}
```

For scripting, use the `TOKEN=$(...)` pattern to capture the token and avoid copy/paste issues:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email": "alice.johnson@email.com", "password": "password"}' \
  | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")
```

### Seeded Users

| Email | Password | Role |
|-------|----------|------|
| admin@greenfieldproperties.com | password | PROPERTY_MANAGER |
| alice.johnson@email.com | password | TENANT |
| bob.smith@email.com | password | TENANT |
| carol.williams@email.com | password | TENANT |

### Role-Based Access

- **Property managers** can manage properties, units, tenants, leases, record manual payments, and issue refunds
- **Tenants** can view their own leases and rent charges, manage their saved cards, and pay rent

## Pagination

All list endpoints use cursor-based pagination with `startAfterId` and `limit` query parameters.

```bash
# First page
curl "http://localhost:8080/api/tenants" -H "Authorization: Bearer $TOKEN"

# Next page
curl "http://localhost:8080/api/tenants?startAfterId=20&limit=10" -H "Authorization: Bearer $TOKEN"
```

Response format:
```json
{
  "content": [...],
  "hasMore": true
}
```

## API Endpoints

### Authentication
- `POST /api/auth/login` — Authenticate and receive JWT token

### Tenants (PM only for list/create/update)
- `GET  /api/tenants` — List all tenants (paginated)
- `GET  /api/tenants/{id}` — Get tenant by ID
- `POST /api/tenants` — Create tenant
- `PUT  /api/tenants/{id}` — Update tenant

### Properties & Units (PM only)
- `GET  /api/properties` — List all properties (paginated)
- `GET  /api/properties/{id}` — Get property by ID
- `POST /api/properties` — Create property
- `GET  /api/properties/{id}/units` — List units for a property (paginated)
- `POST /api/properties/{id}/units` — Create unit

### Leases
- `GET  /api/leases` — List leases (tenants see only their own, PMs see all)
- `GET  /api/leases/{id}` — Get lease by ID
- `GET  /api/leases?tenantId={id}` — Get leases by tenant (PM only)
- `POST /api/leases` — Create lease (PM only)

### Rent Charges
- `GET  /api/rent-charges/{id}` — Get rent charge by ID
- `GET  /api/rent-charges?leaseId={id}` — Get charges by lease (paginated)
- `GET  /api/rent-charges?leaseId={id}&status=PENDING` — Filter by status

### Manual Payments (PM only)
- `GET  /api/payments?rentChargeId={id}` — Get payments for a charge
- `POST /api/payments` — Record a manual payment

### Card Management (TENANT only)
- `POST /api/cards/setup` — Create a Stripe SetupIntent, returns `clientSecret` for frontend card collection
- `POST /api/cards` — Save a confirmed card (after frontend confirms the SetupIntent)
- `GET  /api/cards` — List saved cards (paginated)
- `DELETE /api/cards/{id}` — Remove a saved card

### Credit Card Payments (TENANT)
- `POST /api/credit-card-payments` — Initiate a payment for a rent charge (returns 202 Accepted)
- `GET  /api/credit-card-payments/{id}` — Get payment status
- `GET  /api/credit-card-payments?rentChargeId={id}` — Get payments for a charge

### Refunds (PM only)
- `POST /api/credit-card-payments/{id}/refund` — Issue a full refund

### Webhooks (unauthenticated, HMAC-verified)
- `POST /api/stripe/webhook` — Stripe event receiver

## Stripe Payment Flow — Example

```bash
# 1. Login as Alice (tenant)
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email": "alice.johnson@email.com", "password": "password"}' \
  | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")

# 2. Create a SetupIntent (creates Stripe customer lazily on first call)
curl -s -X POST http://localhost:8080/api/cards/setup \
  -H "Authorization: Bearer $TOKEN"
# Returns: {"clientSecret": "seti_..."}
# Frontend uses clientSecret to collect card via Stripe.js

# 3. Save the confirmed card (after frontend confirms the SetupIntent)
curl -s -X POST http://localhost:8080/api/cards \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"stripePaymentMethodId": "pm_card_visa"}'
# Returns: {"id": 1, "brand": "visa", "lastFour": "4242", "expMonth": 12, "expYear": 2027, "isDefault": true}

# 4. Pay a rent charge
curl -s -X POST http://localhost:8080/api/credit-card-payments \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"rentChargeId": 1, "savedCardId": 1}'
# Returns 202 Accepted: {"id": 1, "status": "PROCESSING", ...}

# 5. Check payment status
curl -s http://localhost:8080/api/credit-card-payments/1 \
  -H "Authorization: Bearer $TOKEN"
# Status transitions to SUCCEEDED after Stripe webhook fires

# 6. Issue a refund (as PM)
PM_TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email": "admin@greenfieldproperties.com", "password": "password"}' \
  | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")

curl -s -X POST http://localhost:8080/api/credit-card-payments/1/refund \
  -H "Authorization: Bearer $PM_TOKEN"
```

## Data Model Additions

### New Tables

**`saved_cards`** — Stripe payment methods attached to a tenant:

| Column | Type | Notes |
|--------|------|-------|
| id | BIGINT | Primary key |
| tenant_id | BIGINT | FK → tenants |
| stripe_payment_method_id | VARCHAR | `pm_xxx` from Stripe |
| card_brand | VARCHAR | visa, mastercard, etc. |
| last_four | VARCHAR | Last 4 digits (display only) |
| exp_month | TINYINT | |
| exp_year | SMALLINT | |
| is_default | BOOLEAN | First card is default |
| created_at | DATETIME | |

**`stripe_webhook_events`** — Deduplication log for processed webhook events:

| Column | Type | Notes |
|--------|------|-------|
| id | BIGINT | Primary key |
| stripe_event_id | VARCHAR | Unique, from Stripe event |
| event_type | VARCHAR | e.g. `payment_intent.succeeded` |
| processed_at | DATETIME | |

### Extended Table

**`payments`** — Extended with Stripe columns:

| Column | Type | Notes |
|--------|------|-------|
| provider | VARCHAR | `STRIPE` or null for manual |
| saved_card_id | BIGINT | FK → saved_cards |
| stripe_payment_intent_id | VARCHAR | `pi_xxx` |
| stripe_charge_id | VARCHAR | `ch_xxx` — used for refund webhook lookup |
| stripe_refund_id | VARCHAR | `re_xxx` |
| failure_code | VARCHAR | Stripe failure code |
| failure_message | VARCHAR | Human-readable failure reason |

## Payment Status Lifecycle

```
POST /api/credit-card-payments
        │
        ▼
    INITIATED ──── Stripe API fails ──── FAILED
        │
        │ (Stripe call succeeds)
        ▼
   PROCESSING
        │
        │ (payment_intent.succeeded webhook)
        ▼
   SUCCEEDED ──── charge.refunded (full) ──── REFUNDED
        │
        └──── charge.refunded (partial) ──── PARTIALLY_REFUNDED
```

A payment row is inserted as `INITIATED` before the Stripe API call. If the call fails for any reason, the row transitions to `FAILED` immediately. This guarantees no payment is left stranded in `INITIATED` after a crash or timeout.

When a payment reaches `SUCCEEDED`, the associated rent charge transitions to `PAID`. A full refund reverts the rent charge to `PENDING`.

## Architecture

```
src/main/kotlin/com/ender/takehome/
├── auth/            # Login endpoint and JWT filter
├── config/          # Security, Stripe, AWS, Jackson configuration
├── dto/             # Shared request/response DTOs (CursorPage, etc.)
├── exception/       # Global error handling
├── leasing/         # Lease and rent charge endpoints
├── ledger/          # Manual payment recording
├── model/           # Domain model classes (RentCharge, RentChargeStatus, etc.)
├── property/        # Property and unit management
├── service/         # Shared services (S3, etc.)
├── stripe/          # Stripe payment feature (StripeApi, StripeModule, StripeDataAccess, StripeModels)
├── tenant/          # Tenant management
└── worker/          # SQS background job processor
```

Each feature package follows a three-file pattern: `*Api.kt` (controller), `*Module.kt` (business logic), `*DataAccess.kt` (jOOQ queries). This codebase uses jOOQ for all database access — no JPA/Hibernate.

### Infrastructure

| Service    | Local               | Purpose                        |
|------------|---------------------|--------------------------------|
| MySQL 8    | Docker (port 3306)  | Primary database               |
| LocalStack | Docker (port 4566)  | S3 file storage + SQS queues   |

### Seed Data

The migrations create sample data: 1 property manager, 2 properties, 4 units, 3 tenants, 2 active leases, rent charges with manual payments, and 4 user accounts.

## Assumptions and Tradeoffs

**Unified payments table vs separate table**: I extended the existing `payments` table with Stripe-specific columns rather than creating a separate `credit_card_payments` table. This keeps the payment ledger unified — a single query shows all payment history for a rent charge regardless of method. The tradeoff is that manual payment rows have nullable Stripe columns, and extending the table required a MySQL-specific `DROP CHECK` constraint workaround in jOOQ's DDL parser. A separate table would have been cleaner schema-wise.

**SetupIntent + PaymentIntent vs Checkout Sessions**: I used SetupIntent for card collection and PaymentIntent for charging. This gives explicit control over the payment method lifecycle and fits an API-first model where the frontend handles card collection via Stripe.js. Checkout Sessions would simplify the flow but hand more control to Stripe's hosted UI.

**Lazy Stripe customer creation**: A Stripe customer is created on the tenant's first call to `POST /api/cards/setup`, not when the tenant account is created. This avoids creating Stripe customers for tenants who never use card payments.

**Webhook-driven lifecycle**: Payment status updates happen via webhook, not by polling Stripe after the PaymentIntent is created. The initial `POST /api/credit-card-payments` returns 202 Accepted with `PROCESSING` status. The client polls `GET /api/credit-card-payments/{id}` or subscribes to updates. This is more resilient than synchronous status updates.

**Idempotency**: PaymentIntent creation uses an idempotency key of `pay-{rentChargeId}-{tenantId}`. If the client retries, Stripe returns the same PaymentIntent rather than creating a duplicate charge.

**Ownership is 404 not 403**: Attempting to pay a rent charge that belongs to a different tenant returns 404, not 403. Returning 403 would confirm the resource exists, which leaks information.

**Card number validation and PCI scope**: The backend never sees raw card numbers. Card details are entered directly into Stripe's frontend SDK (Stripe.js / Stripe Elements) in the browser and sent directly to Stripe's servers — never to this API. What the backend receives is a `pm_xxx` payment method ID (a token). Stripe validates the card number, expiry, and CVC before issuing that token. This design keeps the backend entirely out of PCI DSS scope for card data — the only card data stored locally is the last four digits and expiry date, which are non-sensitive display values.

## What I'd Do Differently for Production

**Retry and dead-letter queue for webhooks**: Currently, failed webhook processing just returns 500 and Stripe retries. For production I'd add a dead-letter queue and alerting for events that fail repeatedly.

**Dispute and chargeback handling**: The current model has no support for chargebacks. A `DISPUTED` status and a corresponding rent charge transition would be needed.

**Stripe customer per-environment isolation**: In production, Stripe customers should be created against a live key with proper environment isolation. The current implementation uses a single `stripe_customer_id` column with no environment tagging.

**Webhook signature key rotation**: The `STRIPE_WEBHOOK_SECRET` is static. Production deployments should support rolling secrets.

**Partial refunds via API**: The refund endpoint currently issues a full refund only. Partial refund support would require accepting an amount parameter and tracking `amount_refunded` alongside the refund ID.

**Card expiry handling**: The current implementation stores expiry dates but does not surface warnings or block payments on expired cards. Stripe handles this at the PaymentIntent level but surfacing it earlier improves UX.

**Pin Stripe SDK version to match account API version**: The webhook handler uses `deserializeUnsafe()` because the Stripe account's API version (`2026-02-25.clover`) is newer than what `stripe-java:26.3.0` expects. `getObject()` silently returns empty on a version mismatch, causing all webhook handlers to silently no-op — payments would never transition out of PROCESSING. In production, the SDK version should be kept in sync with the account's API version so `getObject()` can be used safely.

## How I Used AI

I used Claude (Anthropic) throughout this project as a pair programmer and design partner. Here's an honest account of how:

**Design phase**: I used Claude to think through the data model, API shape, and Stripe integration approach before writing any code. We produced a design document and a decisions log capturing the key tradeoffs (unified vs separate table, SetupIntent vs Checkout Sessions, webhook vs polling, etc.). These are in `docs/ai-artifacts/`.

**Code generation**: Claude generated initial versions of the main source files — `StripeDataAccess.kt`, `StripeModule.kt`, `StripeApi.kt`, and the test files. I reviewed each file before adding it to the repo, caught issues (incorrect jOOQ types, wrong Stripe SDK method signatures, missing error handling), and worked through fixes collaboratively.

**Debugging**: Several non-obvious issues came up during implementation — the jOOQ `DROP CHECK` parser failure, the `expMonth`/`expYear` type mismatch (`Byte` vs `Short`), the `setOffSession` enum vs Boolean discrepancy, a Testcontainers + Docker Desktop incompatibility on Apple Silicon, and a Stripe SDK vs account API version mismatch (`2026-02-25.clover` vs `stripe-java:26.3.0`) that caused `getObject()` to silently return empty on all webhook events. Claude helped diagnose each one systematically.

**Test design**: Claude helped structure the unit tests to cover the critical payment paths — particularly the INITIATED → FAILED crash safety guarantee and webhook idempotency. The integration test approach (bypassing Testcontainers to use the running MySQL directly) came out of debugging the Docker Desktop issue together.

**What I drove**: Architecture decisions, code review before every commit, all debugging of actual errors, the final commit structure, and this README. Claude accelerated the implementation significantly but the design and judgment calls were mine.