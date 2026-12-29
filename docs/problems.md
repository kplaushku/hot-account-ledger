# Problem types

Errors are `application/problem+json` as described in RFC 9457. The `type` of a problem links to its section here.

A refusal (status 422) is recorded under its `Idempotency-Key`: the same request with the same key gets the same refusal
again, even if the reason is gone by then. To try again, send a new key.

## Invalid request

400. The request can never succeed as it is: a missing or malformed field, postings that do not sum to 0, a missing
`Idempotency-Key`. `detail` names the field or the rule. Nothing is recorded, so the key stays free.

## Account not found

404. No account has this id. Open it with `PUT /accounts/{id}`.

## Account defined differently

409. The account exists with another currency or another floor, and neither ever changes. Use another id.

## Key reused

409. The `Idempotency-Key` belongs to a transfer with different postings. A new transfer needs a new key.

## Unknown account

422. A posting names an account that does not exist.

## Mixed currencies

422. The accounts of the transfer do not all have the same currency.

## Insufficient funds

422. The transfer would take an account below its floor. `detail` has the balance and the floor at that moment.

## Unavailable

503. The connection to PostgreSQL failed, or the transfer waited more than 5 seconds for an account that other transfers
were using. It is unknown whether the request took effect: send it again with the same `Idempotency-Key`.

## Unexpected

500. A fault in the service. Its log has the details.
