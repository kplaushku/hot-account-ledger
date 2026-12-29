# 4. Transactional outbox

## Context

Other systems want to know about transfers. Sending the event after the commit loses it if the process dies in
between. Sending it before announces transfers that may never exist. So the transfer's transaction also writes a row
to an outbox, and a publisher sends it later.

A publisher usually remembers the last id it sent and asks for higher ones. Transfers commit out of id order: 11 can
be visible while 10 is still running. That publisher sends 11, remembers it, and never asks for 10.

## Decision

The publisher remembers nothing. It reads the lowest 100 ids in the outbox, sends them in one request, and deletes
them when the endpoint answers 2xx. A transfer that commits late is in the outbox from then on and goes out with the
next batch.

It does all of that in one transaction that holds an advisory lock, so there is one publisher at a time however many
instances run. If it dies anywhere before the commit, PostgreSQL releases the lock and the rows are still there. The
next publisher sends them again, as the same events with the same ids, and the consumer drops what it has seen.

Order: a transfer draws its id while it holds the locks on its accounts with a floor. For each such account, a lower
id has therefore committed earlier, and sending by id is sending in commit order. This holds for the first delivery of
each event even if a publisher that has lost its lock is still sending. Accounts without a floor have no order:
nothing makes their transfers wait for each other.

Events are a CloudEvents batch. The outbox stores only ids, because the event is built from rows that never change.

## Consequences

If the endpoint keeps rejecting one batch, everything behind it waits. Skipping it would break the order. The metric
`ledger_outbox_age_seconds` shows how long the oldest event has been waiting.

The transaction stays open during the HTTP request, at most 10 seconds. It holds a connection and the advisory lock,
and no lock that a transfer needs.

## Alternatives considered

An advisory lock for the whole session. It needs a connection outside the pool, and an instance that hangs keeps it.

Reading changes from the write-ahead log, as Debezium does. It gives the true commit order for every account. It also
needs logical replication, a slot that makes the server keep its log while the consumer is away, and one more service.
