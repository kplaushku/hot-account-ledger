# hot-account-ledger

[![ci](https://github.com/kplaushku/hot-account-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/kplaushku/hot-account-ledger/actions/workflows/ci.yml)

Double-entry ledger service on PostgreSQL, written in Java 21 with Spring Boot and plain SQL. Transfers that share a busy
account, such as a fee account, do not block each other.

- Idempotent transfers with an `Idempotency-Key` header
- Balance limits enforced by the service and by database constraints
- Transactional outbox, events in CloudEvents format
- Errors as RFC 9457 problem details
- Reconciliation of all stored balances

## Quick start

Requires Docker with Compose. The first build takes a few minutes.

```sh
docker compose up --build --wait
sh -v examples/quickstart.sh
docker compose down --volumes
```

The script opens four accounts, transfers 10 euros with a fee of 30 cents, repeats the request and tries to overdraw the
account:

```console
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-17' -d "$payment"; echo
{"id":2,"createdAt":"2026-12-29T08:57:40.498710Z","postings":[{"account":"alice","amount":-1000},{"account":"bob","amount":970},{"account":"fees","amount":30}]}
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-17' -d "$payment"; echo
{"id":2,"createdAt":"2026-12-29T08:57:40.498710Z","postings":[{"account":"alice","amount":-1000},{"account":"bob","amount":970},{"account":"fees","amount":30}]}
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-18' -d '{"postings": [
  {"account": "alice", "amount": -9000}, {"account": "bob", "amount": 9000}]}'; echo
{"detail":"Account alice has 4000 and a floor of 0, so it cannot pay 9000.","status":422,"title":"Insufficient funds","type":"https://github.com/kplaushku/hot-account-ledger/blob/main/docs/problems.md#insufficient-funds"}
```

## API

| Request | Description |
| --- | --- |
| `PUT /accounts/{id}` | Opens an account. `minBalance` is 0, a negative credit line, or `null` for no limit |
| `GET /accounts/{id}` | Account and balance |
| `GET /accounts/{id}/postings` | Postings, newest first, 50 per page |
| `POST /transfers` | 2 to 100 postings that sum to 0. Requires an `Idempotency-Key` header |
| `GET /actuator/health` | Health check |
| `GET /actuator/prometheus` | Metrics |

Errors are documented in [docs/problems.md](docs/problems.md).

## Configuration

| Variable | Description |
| --- | --- |
| `SPRING_DATASOURCE_URL` | JDBC URL of the database |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | Credentials |
| `LEDGER_EVENTS_URL` | Endpoint for events, optional |

`docker compose run --rm ledger reconcile` recomputes every stored balance and exits with 1 if one is wrong.

## How it works

An account with a `minBalance` (a floor) stores its balance, and every transfer locks the row. An account without one is
never locked: its balance is a snapshot plus the postings after it.

A transfer locks the limited accounts in id order, checks the balances and writes transfer, postings, balances and outbox
entry in one statement. A deferred trigger rejects transfers that do not sum to zero. Transfers and postings cannot be
changed or deleted.

An idempotency key keeps its first result, including a refusal. Events are delivered at least once, in commit order for
each account with a limit.

The design decisions are in [docs/decisions](docs/decisions).

## Benchmark

`bench/run.sh` sends the same transfers with a locked and with an unlocked fee account:

```
1000 customers, one fee per transfer, median of 5 rounds of 2 s, latency in ms

        | fee account with a floor        | fee account without a floor     |
clients | transfers/s       p50       p99 | transfers/s       p50       p99 | ratio
      1 |        1116       0.9       1.3 |        1118       0.9       1.3 |  1.0x
      8 |        1133       6.9      23.4 |        2653       2.9       6.5 |  2.3x
     64 |        1136      54.2      91.5 |        2731      23.8      64.3 |  2.4x

reading a fee balance while 8 clients write, median of 300: 1.0 ms with a floor, 1.5 ms without
both fee balances equal the number of acknowledged transfers
```

Apple M5, PostgreSQL 18, service and clients in one Docker VM with 5 CPUs, default PostgreSQL settings. Other runs on the
same day gave ratios between 2.1 and 2.9 with 64 clients.

## Limitations

- Transfers that touch the same limited account are serialized. A transfer waits up to 5 seconds, then returns 503.
- `minBalance` cannot be changed after an account is opened.
- No authentication. The service has to run behind a gateway.
- Data is never deleted, about 700 bytes per transfer. There is no partitioning.
- All events go to one endpoint. A rejected batch blocks the following ones.
- Measured on a laptop, not used in production.

## Development

`./mvnw verify` runs the tests. They require Java 21 or later and Docker.

## Related projects

- [TigerBeetle](https://github.com/tigerbeetle/tigerbeetle) is a database for financial transactions.
- [pgledger](https://github.com/pgr0ss/pgledger) is a ledger in PostgreSQL functions. It locks every account of a
  transfer.
- [Formance Ledger](https://github.com/formancehq/ledger) is a complete ledger product.

## License

[MIT](LICENSE)
