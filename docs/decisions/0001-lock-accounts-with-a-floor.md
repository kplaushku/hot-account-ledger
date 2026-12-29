# 1. Lock only accounts with a floor

## Context

A transfer that can be refused reads a balance, decides, and writes it back. No other transfer may come in between, so
the usual design locks every account of the transfer until it commits. Two customers rarely meet. The fee account is
in every transfer, so every transfer waits for the one before it, including its write to disk.

## Decision

The lock is needed for one decision, whether an account has enough money, and that decision never involves an account
without a floor. No transfer waits for such an account or updates a row of it. A transfer inserts a posting for it,
like for any other account, and its balance is added up when somebody reads it.

Accounts with a floor keep a balance row. A transfer locks those rows in one statement, in id order, so two transfers
cannot wait for each other. Whether an account has a floor is decided when it is opened and never changes.

## Consequences

Reading the balance of an open account means adding up the postings since its last snapshot (see decision 2). Such an
account cannot get a floor later, and no transfer can say what its balance was right after it.

It does nothing for a busy account that needs a floor. Transfers that pay out of the same prepaid balance still queue,
because each of them depends on the one before.

The foreign key from posting to account still takes a lock on the fee account's row, a shared one (`FOR KEY SHARE`),
and that looked like the next bottleneck. In a one-off comparison with pgbench at 64 clients, nine interleaved rounds,
the median was 5,276 transfers per second with the key and 5,344 without, too close to tell apart. So the key stays,
at the cost of 23% more WAL.

## Alternatives considered

Locking the fee account last, or only when its balance is written. That shortens the queue by one round trip. The lock
still covers the commit, which waits for the disk.

Splitting the fee account into N rows and picking one at random. Transfers still wait when they pick the same row, the
reader still adds up, and somebody has to choose N and change it as traffic grows.

Booking fees later in a batch. Until the batch runs, committed transfers do not sum to zero, and that is the one
invariant the database checks for every transfer.

Optimistic concurrency or `SERIALIZABLE`. Every pair of transfers conflicts on the fee account, so the losers repeat
their work instead of waiting for their turn.
