package com.flashbook.identity;

import com.flashbook.shared.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

@RestController
@Profile("demo")
@RequestMapping("/api/v1")
class Accounts {
    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final Tokens tokens;
    private final String dummyHash;

    Accounts(JdbcClient db, PasswordEncoder encoder, Tokens tokens) {
        this.db=db;
        this.encoder=encoder;
        this.tokens=tokens;
        dummyHash=encoder.encode(UUID.randomUUID().toString());
    }

    record Login(@NotBlank @Email @Size(max=254) String email, @NotBlank @Size(max=72) String password) {}
    record Account(long id, String role, String passwordHash) {}
    record Block(@NotNull Boolean blocked) {}
    record Customer(long customerId, String email, boolean blocked) {}
    record Customers(List<Customer> items, int page, int size, boolean hasNext) {}

    @PostMapping("/auth/login")
    ResponseEntity<Tokens.Session> login(@Valid @RequestBody Login input) {
        var account = db.sql("""
                SELECT id,role,password_hash FROM users WHERE lower(email)=lower(?)
                AND (role='CUSTOMER' OR blocked_at IS NULL) AND password_hash<>'disabled'
                """).param(input.email()).query(Account.class).optional();
        String hash = account.map(Account::passwordHash).orElse(dummyHash);
        if (input.password().getBytes(StandardCharsets.UTF_8).length > 72
                || !encoder.matches(input.password(),hash) || account.isEmpty()) {
            throw new ApiException(401,"INVALID_CREDENTIALS","Incorrect email or password.");
        }
        var user = account.get();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tokens.issue(user.id(),user.role()));
    }

    @GetMapping("/admin/customers")
    Customers customers(@RequestParam(required=false) String email,
                        @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        if (page < 0 || size < 1 || size > 100) throw ApiException.invalid("Invalid page or size.");
        var items = db.sql("""
                SELECT id AS customer_id,email,blocked_at IS NOT NULL AS blocked FROM users
                WHERE role='CUSTOMER' AND (CAST(? AS text) IS NULL OR lower(email)=lower(?))
                ORDER BY id LIMIT ? OFFSET ?
                """).params(email,email,size+1,(long)page*size).query(Customer.class).list();
        return new Customers(items.subList(0,Math.min(size,items.size())),page,size,items.size()>size);
    }

    @Transactional
    @PutMapping("/admin/customers/{id}/block")
    public Customer block(@PathVariable long id, @Valid @RequestBody Block input) {
        Customer updated = db.sql("""
                UPDATE users SET blocked_at=CASE WHEN ? THEN coalesce(blocked_at,clock_timestamp()) END
                WHERE id=? AND role='CUSTOMER'
                RETURNING id AS customer_id,email,blocked_at IS NOT NULL AS blocked
                """).params(input.blocked(),id).query(Customer.class).optional().orElseThrow(ApiException::missing);
        if (updated.blocked()) {
            db.sql("""
                    UPDATE bookings SET status='CANCELLED',closed_at=clock_timestamp(),close_reason='BLOCKED'
                    WHERE customer_id=? AND status='HELD'
                    """).param(id).update();
        }
        return updated;
    }
}
