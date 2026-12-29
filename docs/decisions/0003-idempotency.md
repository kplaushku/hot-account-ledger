# 3. Idempotency keys keep refusals

## Context

A client whose connection drops repeats the request with the same `Idempotency-Key`. If the first attempt moved the
money, the retry has to return that transfer. The key is a unique column of the transfer, so both commit together and
a crash after the commit changes nothing.

The question is what to do with the key of a transfer that was refused.

## Decision

A refusal that depends on the state of the ledger (insufficient funds, unknown account, mixed currencies) is recorded
under its key, and every retry gets the same refusal. To try again, a client sends a new key.

Suppose a payment is refused and the shop tells its customer that it failed. A delayed copy of the request arrives
after the customer has topped up. If the refusal had left no trace, the money would move now.

TigerBeetle has the same rule: a transfer id that failed for a reason of this kind keeps failing with
[`id_already_failed`](https://github.com/tigerbeetle/tigerbeetle/blob/aea893f0298328321d57015d84717082358c2d2d/docs/reference/requests/create_transfers.md#id_already_failed).

Requests that can never succeed, such as postings that do not sum to zero, get a 400 and are not recorded. Repeating
them gives the same answer anyway.

## Consequences

Each refusal is an insert and a commit. Keys are never deleted, so the table keeps one index entry per request for
good.

Reusing a key for a different transfer answers 409. The [IETF
draft](https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/) for this header suggests 422. Here
422 means that the ledger has decided and recorded it, and a client should be able to tell the two apart by status.

## Alternatives considered

Looking the key up before posting. Two copies of a request that arrive together both find nothing. Inserting the key
and letting the unique index decide has no such gap, and a copy that arrives meanwhile waits for the outcome.

Expiring keys after some days, to save disk space. A retry after that moves the money twice.

Storing the response. A transfer never changes, so the response can be built again from its row.
