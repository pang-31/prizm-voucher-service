# voucher-service

Internal campaign voucher redemption service.

Clients run promotional campaigns; each campaign has a fixed stock of vouchers.
End users redeem a voucher code via the storefront, which calls this service.

## Running

```
./gradlew bootRun
```

H2 in-memory DB, seeded from `src/main/resources/schema.sql` + `data.sql` on startup.

## Endpoints

| Method | Path | Notes |
|---|---|---|
| POST | `/vouchers/{code}/redeem?userId=...` | Redeem a voucher |
| POST | `/vouchers/{code}/void` | Mark a voucher void |
| GET | `/campaigns/{id}/stats` | Stock + redemption counts |
| GET | `/campaigns/by-client/{clientCode}/stats` | Same, per client |

Redeem failures return HTTP 200 with `"result": "FAILED"` and a `message`.

## Per-user redemption limit

Each campaign has `max_redemptions_per_user` (column on `campaign`, default `2`,
must be at least 1). Once a user has that many redemptions in a campaign, further
redeems are rejected:

```json
{ "result": "FAILED", "message": "Redemption limit reached: each user may redeem at most 2 vouchers in this campaign" }
```

- Counted per `userId` per campaign, from the `redemption` table.
- Redemptions whose voucher was later voided still count: voiding doesn't hand the redemption back.
- A blank `userId` is rejected with `userId is required`.
- The limit is shown as `maxRedemptionsPerUser` in the campaign stats endpoints.

Redeems take database row locks on the voucher and its campaign, so concurrent
requests (including across instances) can't exceed the limit, double-redeem a
voucher or oversell stock.

## Sample data

Campaign 1 (`ACME`, "Raya Flash Deal") — vouchers `RAYA-0001` … `RAYA-0006`
Campaign 2 (`NOVA`, "Merdeka Giveaway") — vouchers `MRDK-0001`, `MRDK-0002`
Campaign 3 (`ACME`) — inactive, no stock

All seeded campaigns use the default limit of 2.

`user-99` already has redemption history on campaign 1 (`RAYA-0004`, and `RAYA-0005`
which was later voided), so they're already at the limit there.

## Tests

```
./gradlew test
```
