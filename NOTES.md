# NOTES

## What I changed and why

**Data model.** New column `campaign.max_redemptions_per_user INT NOT NULL DEFAULT 2` with
`CHECK (>= 1)`, plus an index on `redemption(campaign_id, user_id)` for the count. The column
default is what gives existing campaigns a limit of 2, so `data.sql` is deliberately untouched:
the seeded campaigns demonstrate the default. Against a real database this would ship as:

```sql
ALTER TABLE campaign ADD COLUMN max_redemptions_per_user INT NOT NULL DEFAULT 2;
ALTER TABLE campaign ADD CONSTRAINT chk_campaign_max_redemptions_per_user
    CHECK (max_redemptions_per_user >= 1);
CREATE INDEX idx_redemption_campaign_user ON redemption (campaign_id, user_id);
```

**Enforcement.** `redeem()` counts the user's rows in `redemption` for that campaign and rejects
once the count reaches the limit, using the existing failure convention:
`200 {"result":"FAILED","message":"Redemption limit reached: each user may redeem at most 2 vouchers in this campaign"}`.
The check runs after the existing voucher/campaign checks, immediately before any writes, so a
rejected request changes nothing. No new table was needed; `redemption` already records who
redeemed what in which campaign.

**Concurrency (the bulk of the work).** `redeem()` had no transaction: each `save()` committed on
its own and every check was read-then-write. I wrote concurrency tests first (10 threads released
together) and they failed on every run:

| Scenario | Expected | Before |
|---|---|---|
| One user, limit 2, 10 different vouchers | 2 succeed | 8–10 succeed |
| 10 users, one voucher | 1 succeeds | 10 succeed |
| Stock 3, 10 users | 3 succeed | 10 succeed, stock negative |

The second row means a naive limit check is bypassable; the other two were already broken before
this change. The fix: all checks and writes run in one transaction that takes row locks
(`SELECT ... FOR UPDATE`) on the voucher, then its campaign, always in that order (so no deadlock).
The campaign lock serialises redemptions per campaign, which makes the stock decrement and the
per-user count-then-insert atomic. I used database locks, not `synchronized`/in-memory locks, so
it holds across multiple instances *sharing a database*.

**Audit after commit.** The audit HTTP call (a `RestTemplate` with no timeouts) moved outside the
transaction. Left inside, a slow audit service would hold the campaign lock and stall every
redemption in that campaign. It still only fires for a persisted redemption, as before.
`TransactionTemplate` instead of `@Transactional` keeps both halves visible in one method and
avoids Spring's self-invocation proxy trap.

**Smaller things.** A blank `userId` is rejected (otherwise every caller without an id shares one
limit bucket). The stats endpoints include `maxRedemptionsPerUser`. README documents the
behaviour.

**Tests.** Existing tests shared one in-memory DB with no reset, and made real HTTP calls to the
audit host on every success. Each test class now reloads `schema.sql` + `data.sql` per test and
mocks `AuditClient`. 14 new tests (limit behaviour + concurrency), 17 total, all green.

## Decisions and assumptions

- **Voided redemptions still count toward the limit.** Voiding doesn't return stock and the stats
  endpoint already counts voided vouchers as redeemed, so the codebase treats a void as not
  undoing a redemption. Also safer if void is used against abuse. Consequence: seeded `user-99`
  (one redeemed + one voided on campaign 1) is already at the limit.
- **The limit applies going forward.** Users already over a newly set limit keep what they have;
  they just can't redeem more.
- **`userId` is opaque.** No trimming or case-folding; the limit is only as good as the identity
  the storefront passes.
- **No endpoint for setting the limit.** This service has no campaign admin API; campaigns are
  managed in the database.

## Noticed but deliberately did not change

- **Hard-coded audit API key** in `AuditClient`, sent in the request body. Should move to a secret
  store and be rotated, but that needs the audit service's owners; out of scope.
- **`schema.sql` drops every table on startup** (`sql.init.mode: always`) and there are no
  migrations (Flyway/Liquibase). Fine for the H2 demo, destructive against a real database.
- **Failures return HTTP 200.** Switching to 4xx would break existing storefront integrations
  without coordination.
- **Audit reliability.** Synchronous, no timeouts, failures logged without the exception and never
  retried, so audit events can be silently lost.
- **`POST /vouchers/{code}/void`** has no auth, voids redeemed vouchers without returning stock or
  auditing, and isn't locked. A void racing a redeem can overwrite `redeemed_by`/`redeemed_at`.
- **Smaller:** `findById().get()` returns a 500 for an unknown campaign; stats does one query per
  voucher (N+1); seeded `remaining_stock` (100) doesn't match the 6 vouchers; no unique constraint
  on `voucher.code` and no foreign keys; status strings instead of an enum; mixed field/constructor
  injection; open-in-view left at Spring's default.

## Trade-offs of the approach

- One lock per campaign caps throughput on a very hot campaign. Every redemption already has to
  update that row for stock, so it's no worse than the stock update itself requires, but under
  flash-sale load lock waits could hit the DB lock timeout and surface as 500s.
- The locks only help across instances if the instances share a database. With today's in-memory
  H2, every instance has its own copy of the data.
- Verified on H2 only. Locking semantics should be re-checked on the production database engine.

## What I'd do next with another day

- Machine-readable reason codes in `RedeemResponse` (e.g. `USER_LIMIT_REACHED`) so storefronts can
  localise messages, then a coordinated move to proper HTTP statuses.
- Flyway, with the column addition as a real migration.
- Run the concurrency tests against the production DB engine (Testcontainers) and load-test the
  per-campaign lock. If it's a bottleneck, switch to atomic conditional updates
  (`... SET remaining_stock = remaining_stock - 1 WHERE id = ? AND remaining_stock > 0`) and a
  per-(campaign, user) counter row.
- Unique constraint on `redemption(voucher_id)` as a database-level backstop against double redemption.
- Audit via a transactional outbox, with timeouts and the key externalised.
- Agree void semantics with product (fraud vs. cancellation; maybe a separate "cancel" that
  returns stock and the user's allowance).

## Reflections

**What did you get wrong first, and how did you notice?**
Before prompting the ai, i've read throught the code and data, i was not sure on what a "VOID" voucher means. After letting the ai to analyze the code and explain all the thing and his plan on the changes, then i only know what a VOID voucher is and what the program is missing on handling on this VOID voucher. But this is definitely need BA side to let me know on what the handling should be for this kind of voucher. For now, i'll count it as redeemed voucher too.

**Which AI suggestion did you reject, and why?**
I actually didn't reject any suggestion on the main task that needs to be done. After reviewing the steps that he will make, the suggestion is meeting the requirements. 

**What took you longest?**
Setting up the project and github: It's been a long time since i do this. At my current workplace, the project is fixed for almost more than a year, so its been awhile to set up all the thing.
Waiting for the AI to response: Its convenient to use ai to help to analyze all the requirements and changing the program but still have to review it step by step to make sure it is on the right track. But this time the step given by ai is following the requirements itself so i didn't reject much of it.
Getting familiar with the code and logic: Even with the assistance from ai, will still need to check on the program flow. This definitely require some time to understand the flow. 
Export AI Conversation Log: First time exporting the log, never know it will hit the "Opus 5.5's safeguards flagged this message. This sometimes happens with safe, normal conversations. Learn more.
Category: reasoning_extraction" error. After sevral try, and finally when i change to other model, the conversation can finally be exported
