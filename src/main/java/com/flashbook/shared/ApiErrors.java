package com.flashbook.shared;

import java.net.URI;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> domain(ApiException ex) {
        return problem(ex.status, ex.code, ex.getMessage(), null);
    }

    record FieldError(String field, String message) {}

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemDetail> fields(MethodArgumentNotValidException ex) {
        var response = domain(ApiException.invalid("Check the request fields."));
        response.getBody().setProperty("errors", ex.getBindingResult().getFieldErrors().stream()
                .map(e -> new FieldError(e.getField(), e.getDefaultMessage())).toList());
        return response;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> malformed() {
        return domain(ApiException.invalid("Check JSON, parameter types and timestamp offsets."));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> integrity(DataIntegrityViolationException ex) {
        if (ex.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
            return problem(409, "HALL_OVERLAP", "Another published show occupies this hall.", null);
        }
        return unexpected(ex);
    }

    @ExceptionHandler(TransientDataAccessException.class)
    ResponseEntity<ProblemDetail> busy(TransientDataAccessException ex) {
        return problem(503, "TEMPORARILY_UNAVAILABLE", "Please retry later.", ex);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception ex) {
        if (ex instanceof ErrorResponse error && error.getStatusCode().is4xxClientError()) {
            int status = error.getStatusCode().value();
            if (status == 404) return domain(ApiException.missing());
            return problem(status, "INVALID_REQUEST", "Check the HTTP request.", null);
        }
        return problem(500, "INTERNAL_ERROR", "Unexpected server error.", ex);
    }

    private ResponseEntity<ProblemDetail> problem(int status, String code, String detail, Exception ex) {
        var trace = UUID.randomUUID().toString();
        if (ex != null) log.error("Request failed traceId={}", trace, ex);
        var body = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), detail);
        body.setType(URI.create("urn:flashbook:problem:" + code.toLowerCase(Locale.ROOT).replace('_','-')));
        body.setProperty("code", code);
        body.setProperty("traceId", trace);
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        return response.body(body);
    }
}
