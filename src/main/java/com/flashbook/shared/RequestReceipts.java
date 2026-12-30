package com.flashbook.shared;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.function.Supplier;

@Component
public class RequestReceipts {
    private final JdbcClient db;
    private final ObjectMapper json;

    public RequestReceipts(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    // The key, business writes and response must commit or roll back together.
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T once(long customer, String operation, String key, String fingerprint,
                      int status, Class<T> type, Supplier<T> work) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "KEY_REQUIRED", "Supply an Idempotency-Key header.");
        }
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw ApiException.invalid("Invalid Idempotency-Key.");
        }
        int created = db.sql("""
                INSERT INTO idempotency_keys(user_id,operation,request_key,request_fingerprint)
                VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                """).params(customer, operation, key, fingerprint).update();
        if (created == 0) {
            // READ COMMITTED gives this statement a fresh snapshot after waiting on a duplicate.
            return db.sql("""
                    SELECT request_fingerprint,response_body FROM idempotency_keys
                    WHERE user_id=? AND operation=? AND request_key=?
                    """).params(customer, operation, key).query((rs, row) -> {
                if (!fingerprint.equals(rs.getString(1))) {
                    throw new ApiException(409, "KEY_REUSED", "This key belongs to a different request.");
                }
                return json.readValue(rs.getString(2), type);
            }).single();
        }
        T result = work.get();
        db.sql("""
                UPDATE idempotency_keys SET response_code=?,response_body=CAST(? AS jsonb)
                WHERE user_id=? AND operation=? AND request_key=?
                """).params(status, json.writeValueAsString(result), customer, operation, key).update();
        return result;
    }
}
