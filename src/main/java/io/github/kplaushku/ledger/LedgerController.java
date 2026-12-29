package io.github.kplaushku.ledger;

import static io.github.kplaushku.ledger.LedgerException.Reason.INVALID_REQUEST;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class LedgerController {

    private static final int MAX_PAGE = 500;

    private final Accounts accounts;
    private final Transfers transfers;

    LedgerController(Accounts accounts, Transfers transfers) {
        this.accounts = accounts;
        this.transfers = transfers;
    }

    record AccountRequest(String currency, Long minBalance) {
    }

    record TransferRequest(List<Posting> postings) {
    }

    record Page(List<Accounts.Entry> postings, String next) {
    }

    @PutMapping("/accounts/{id}")
    ResponseEntity<Account> open(@PathVariable String id, @RequestBody AccountRequest request) {
        boolean created = accounts.open(id, request.currency(), request.minBalance());
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).body(accounts.find(id));
    }

    @GetMapping("/accounts/{id}")
    Account account(@PathVariable String id) {
        return accounts.find(id);
    }

    @GetMapping("/accounts/{id}/postings")
    Page postings(@PathVariable String id, @RequestParam(defaultValue = "" + Long.MAX_VALUE) long before,
            @RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > MAX_PAGE) {
            throw new LedgerException(INVALID_REQUEST, "limit is a number from 1 to %d.".formatted(MAX_PAGE));
        }
        List<Accounts.Entry> found = accounts.entries(id, before, limit + 1);
        if (found.size() <= limit) {
            return new Page(found, null);
        }
        List<Accounts.Entry> page = found.subList(0, limit);
        return new Page(page, "/accounts/%s/postings?before=%d&limit=%d".formatted(id, page.getLast().id(), limit));
    }

    @PostMapping("/transfers")
    @ResponseStatus(HttpStatus.CREATED)
    Transfer post(@RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody TransferRequest request) {
        return transfers.post(key, request.postings());
    }
}
