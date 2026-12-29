# 2. Balance snapshots

## Context

The balance of an account without a floor is a snapshot, "all postings up to id N add up to X", plus the postings
after N. Ids come from a sequence when a posting is inserted, but postings become visible when their transaction
commits, and that happens in any order:

| Transfer A              | Transfer B              | Snapshot                         |
|-------------------------|-------------------------|----------------------------------|
| inserts posting 10      |                         |                                  |
|                         | inserts posting 11      |                                  |
|                         | commits                 |                                  |
|                         |                         | adds up to 11, cannot see 10     |
| commits                 |                         |                                  |
|                         |                         | every reader starts after 11     |

Posting 10 is lost from the balance for good, without an error.

## Decision

One run of the job picks a boundary: the highest visible posting id, and a transaction id drawn at that moment. A
later run uses the boundary once `pg_snapshot_xmin(pg_current_snapshot())` has reached that transaction id, which
means that every older transaction has ended. Whoever inserted a lower posting id did so before the boundary was
visible, and had its transaction id before that, so it is one of those older transactions.

`pg_snapshot_xmax` looks like the same bound without the new transaction id, and it is wrong. PostgreSQL defines it as
one past the highest *completed* transaction id, so a transaction with exactly that id can still be running. The test
`aPostingThatCommitsLateUnderALowerIdIsNotLost` runs both orders of transaction ids, and only one of them exposes
this.

## Consequences

A transaction that writes and stays open, in any database of the server, holds the snapshots back. Balances stay right
and take longer to read. Read-only transactions have no transaction id and do not matter.

A balance is exact at a posting id only below the last snapshot. Above it, a read returns what is committed at that
moment, and a posting with a lower id than one already counted may still arrive.

The argument needs ids that are drawn in time order, so the sequence must keep its default cache of 1.

## Alternatives considered

No snapshot. In a one-off test with two million postings on one account, adding them all up took 410 ms. With a
snapshot and 10,000 postings after it, the same balance took 2.2 ms.

Storing the transaction id in each posting and taking snapshots by it. That needs no waiting and fits in one
statement. But a restored dump lives in a server whose transaction ids start again from a low number. New postings
would count as older than the snapshot and never be added, again without an error.

Locking the posting table for a moment. It is simple and correct, and every transfer would queue behind the lock while
it waits for the slowest one, once per snapshot.
