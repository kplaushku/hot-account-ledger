package io.github.kplaushku.ledger;

import java.time.Instant;
import java.util.List;

record Transfer(long id, Instant createdAt, List<Posting> postings) {
}
