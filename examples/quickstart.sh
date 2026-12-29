ledger=${LEDGER:-localhost:8080}
json='Content-Type: application/json'

# bank and fees have no floor
curl -sX PUT $ledger/accounts/bank  -H "$json" -d '{"currency": "EUR", "minBalance": null}'; echo
curl -sX PUT $ledger/accounts/fees  -H "$json" -d '{"currency": "EUR", "minBalance": null}'; echo
curl -sX PUT $ledger/accounts/alice -H "$json" -d '{"currency": "EUR", "minBalance": 0}'; echo
curl -sX PUT $ledger/accounts/bob   -H "$json" -d '{"currency": "EUR", "minBalance": 0}'; echo

curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: topup-1' -d '{"postings": [
  {"account": "bank", "amount": -5000}, {"account": "alice", "amount": 5000}]}'; echo

# Alice pays Bob, and the client sends the request twice
payment='{"postings": [
  {"account": "alice", "amount": -1000}, {"account": "bob", "amount": 970}, {"account": "fees", "amount": 30}]}'
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-17' -d "$payment"; echo
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-17' -d "$payment"; echo
curl -s $ledger/accounts/bob; echo

# More than she has
curl -s $ledger/transfers -H "$json" -H 'Idempotency-Key: order-18' -d '{"postings": [
  {"account": "alice", "amount": -9000}, {"account": "bob", "amount": 9000}]}'; echo
