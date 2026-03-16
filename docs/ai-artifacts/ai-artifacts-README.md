# AI Artifacts

This folder contains intermediate materials produced during the design and implementation
of the Stripe credit card payment feature.

## Contents

- `stripe-payment-design.md` — Full design document covering data model, API design,
  payment lifecycle, security considerations, and tradeoffs. Produced collaboratively
  with Claude prior to writing any code. Went through multiple iterations as design
  decisions evolved.

- `design-decisions-and-research.md` — 11 design questions worked through before and
  during implementation, each with a finding and a decision. Covers Stripe API pattern
  selection, schema design tradeoffs, idempotency strategy, webhook handling, security
  decisions, and scalability considerations.

## How AI was used

Claude (claude.ai) was used as a thought partner throughout this project:

- **Codebase analysis** — reviewing existing patterns (jOOQ, module structure, JWT auth,
  cursor pagination) before writing any new code, so the implementation fits naturally
  into the codebase conventions
- **Design exploration** — evaluating multiple Stripe integration approaches (Checkout
  Sessions vs SetupIntent + PaymentIntent), schema options (unified vs separate payment
  tables), and security tradeoffs (403 vs 404 on ownership violations)
- **Design documentation** — drafting and iterating on the design document and research
  notes across multiple rounds of revision as decisions were refined
- **Edge case identification** — surfacing practical issues like the dual webhook lookup
  requirement for refund events, the INITIATED status for crash-safe payment records,
  and the stripe_webhook_events deduplication table
- **Implementation guidance** — generating code for migrations, data access layer, business
  logic, controllers, and tests following the existing codebase patterns

All architectural decisions, tradeoffs, and final implementation judgments are my own.
Where Claude suggested an approach, I evaluated it, pushed back where needed, and made
the final call.
