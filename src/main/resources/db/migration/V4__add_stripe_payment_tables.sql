-- ============================================================================
-- Stripe credit card payment support
-- ============================================================================
-- Adds:
--   1. stripe_customer_id on tenants (lazy, nullable)
--   2. saved_cards table — card metadata per tenant (no raw PAN)
--   3. Stripe columns on payments table — extends unified ledger
--   4. stripe_webhook_events table — idempotent webhook deduplication
--   5. Indexes for all hot query paths
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1. Add Stripe customer ID to tenants
--    Populated lazily on first card setup — NULL means tenant has no Stripe account yet
-- ----------------------------------------------------------------------------
ALTER TABLE tenants
    ADD COLUMN stripe_customer_id VARCHAR(255) NULL;

-- ----------------------------------------------------------------------------
-- 2. Saved cards
--    Stores card display metadata and Stripe PaymentMethod ID per tenant.
--    No raw card numbers — only pm_xxxxx reference IDs and safe display fields.
-- ----------------------------------------------------------------------------
CREATE TABLE saved_cards (
    id                       BIGINT        AUTO_INCREMENT PRIMARY KEY,
    tenant_id                BIGINT        NOT NULL,
    stripe_payment_method_id VARCHAR(255)  NOT NULL,
    card_brand               VARCHAR(50)   NOT NULL,
    last_four                CHAR(4)       NOT NULL,
    exp_month                TINYINT       NOT NULL,
    exp_year                 SMALLINT      NOT NULL,
    is_default               BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at               TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_saved_cards_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id),
    CONSTRAINT uq_saved_cards_pm_id  UNIQUE (stripe_payment_method_id)
);

-- Listing a tenant's saved cards — called on every payment page load
CREATE INDEX idx_saved_cards_tenant_id ON saved_cards(tenant_id);

-- ----------------------------------------------------------------------------
-- 3. Extend payments table for Stripe card payment lifecycle
--    Manual payments are unaffected — they get provider=MANUAL, status=SUCCEEDED.
--    Card payments use provider=STRIPE and go through the full lifecycle.
-- ----------------------------------------------------------------------------

-- Drop existing payment_method CHECK to add CARD as a valid value.
-- jOOQ DDL parser does not support DROP CHECK (MySQL-specific syntax).
-- This is handled by adding parseIgnoreCommentStart/Stop config in build.gradle.kts
-- [jooq-ignore-start]
ALTER TABLE payments DROP CHECK chk_manual_payments_method;
-- [jooq-ignore-stop]
ALTER TABLE payments
    ADD CONSTRAINT chk_payments_method CHECK (payment_method IN ('CASH', 'CHECK', 'OTHER', 'CARD'));

-- Add Stripe-specific columns
ALTER TABLE payments
    ADD COLUMN provider                 VARCHAR(20)   NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN status                   VARCHAR(50)   NOT NULL DEFAULT 'SUCCEEDED',
    ADD COLUMN stripe_payment_intent_id VARCHAR(255)  NULL,
    ADD COLUMN stripe_charge_id         VARCHAR(255)  NULL,
    ADD COLUMN stripe_refund_id         VARCHAR(255)  NULL,
    ADD COLUMN saved_card_id            BIGINT        NULL,
    ADD COLUMN failure_code             VARCHAR(255)  NULL,
    ADD COLUMN failure_message          VARCHAR(1000) NULL,
    ADD COLUMN updated_at               TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    ADD CONSTRAINT uq_payments_stripe_pi_id    UNIQUE (stripe_payment_intent_id),
    ADD CONSTRAINT uq_payments_stripe_charge_id UNIQUE (stripe_charge_id),
    ADD CONSTRAINT fk_payments_saved_card       FOREIGN KEY (saved_card_id) REFERENCES saved_cards(id),
    ADD CONSTRAINT chk_payments_provider        CHECK (provider IN ('MANUAL', 'STRIPE')),
    ADD CONSTRAINT chk_payments_status          CHECK (status IN ('INITIATED', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'REFUNDED', 'PARTIALLY_REFUNDED'));

-- Webhook handler and duplicate-payment check: lookup by rent charge + provider
CREATE INDEX idx_payments_rent_charge_stripe ON payments(rent_charge_id, provider);

-- Webhook handler: lookup payment by Stripe PaymentIntent ID
CREATE INDEX idx_payments_stripe_pi_id ON payments(stripe_payment_intent_id);

-- Webhook handler: lookup payment by Stripe Charge ID (used for charge.refunded events)
CREATE INDEX idx_payments_stripe_charge_id ON payments(stripe_charge_id);

-- ----------------------------------------------------------------------------
-- 4. Stripe webhook events — deduplication table
--    Stripe guarantees at-least-once delivery. Before processing any webhook,
--    check if stripe_event_id already exists. If it does, return 200 immediately.
--    The UNIQUE constraint handles simultaneous duplicate deliveries — the second
--    insert fails with a constraint violation, caught and treated as a no-op.
-- ----------------------------------------------------------------------------
CREATE TABLE stripe_webhook_events (
    id              BIGINT       AUTO_INCREMENT PRIMARY KEY,
    stripe_event_id VARCHAR(255) NOT NULL,
    event_type      VARCHAR(100) NOT NULL,
    processed_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_stripe_webhook_events_event_id UNIQUE (stripe_event_id)
);
