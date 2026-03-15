# AI Artifacts

This folder contains intermediate materials produced during the design and implementation
of the Stripe credit card payment feature.

## Contents

- `stripe-payment-design.md` — Full design document covering data model, API design,
  payment lifecycle, security considerations, and tradeoffs. Produced collaboratively
  with Claude prior to writing any code.

## How AI was used

Claude (claude.ai) was used as a thought partner throughout this project:
- Analyzing the existing codebase to understand patterns and conventions
- Designing the data model and payment status lifecycle
- Designing the API surface and request/response shapes
- Identifying edge cases (concurrency, idempotency, ownership checks)
- Drafting the design document

All architectural decisions, tradeoffs, and final implementation are my own.