package io.github.kplaushku.ledger;

import java.net.URI;
import java.util.Locale;
import java.util.stream.Collectors;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;

/** Maps every error to RFC 9457 problem details. */
@RestControllerAdvice
class ProblemHandler extends ResponseEntityExceptionHandler {

    private static final String TYPES = "https://github.com/kplaushku/hot-account-ledger/blob/main/docs/problems.md#";
    private static final String LOCK_TIMEOUT = "55P03";

    @ExceptionHandler
    ProblemDetail refused(LedgerException e) {
        return problem(switch (e.reason) {
            case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case ACCOUNT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case ACCOUNT_DEFINED_DIFFERENTLY, KEY_REUSED -> HttpStatus.CONFLICT;
            case UNKNOWN_ACCOUNT, MIXED_CURRENCIES, INSUFFICIENT_FUNDS -> HttpStatus.UNPROCESSABLE_CONTENT;
        }, e.reason.name(), e.getMessage());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class,
        TransactionException.class})
    ProblemDetail unavailable(Exception e) {
        logger.warn("The database did not answer: " + e);
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE",
                "The database did not answer, so the request may or may not have taken effect. "
                        + "Send it again, with the same Idempotency-Key if it has one.");
    }

    @ExceptionHandler
    ProblemDetail unexpected(Exception e) {
        if (e instanceof UncategorizedSQLException sql && LOCK_TIMEOUT.equals(sql.getSQLException().getSQLState())) {
            return unavailable(e);
        }
        logger.error("Unexpected error", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "UNEXPECTED", "The log of the service has the details.");
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String detail = "The body is missing.";
        if (e.getCause() instanceof JacksonException json) {
            String reason = json instanceof DatabindException
                    ? "missing, unknown, or not of the expected type. Amounts are whole numbers."
                    : json.getOriginalMessage();
            detail = "The body is not the expected JSON. " + field(json) + reason;
        }
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail));
    }

    private static String field(JacksonException json) {
        String path = json.getPath().stream()
                .map(at -> at.getPropertyName() == null ? "[" + at.getIndex() + "]" : "." + at.getPropertyName())
                .collect(Collectors.joining());
        return path.isEmpty() ? "" : path.substring(1) + ": ";
    }

    private static ProblemDetail problem(HttpStatus status, String name, String detail) {
        String words = name.toLowerCase(Locale.ROOT).replace('_', ' ');
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPES + words.replace(' ', '-')));
        problem.setTitle(words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1));
        return problem;
    }
}
