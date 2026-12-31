package com.flashbook.billing;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

// The local provider has its own ledger and commits independently of booking updates.
@Component
class Simulator {
    private final JdbcClient db;
    Simulator(JdbcClient db) { this.db = db; }

    record Result(String reference, String outcome) {}

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result charge(UUID attempt, long amount, boolean eligible) {
        // Reuse the recorded outcome after a lost reply, even if the customer has since lost the seat.
        db.sql("""
                INSERT INTO simulator_operations(kind,operation_ref,provider_ref,amount_paise,outcome)
                VALUES ('CHARGE',?,gen_random_uuid()::text,?,?)
                ON CONFLICT (kind,operation_ref) DO NOTHING
                """).params(attempt,amount,eligible ? "SUCCEEDED" : "FAILED").update();
        return lookup("CHARGE",attempt,amount);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result refund(UUID ref, long amount, String charge, boolean retry) {
        db.sql("""
                INSERT INTO simulator_operations(kind,operation_ref,provider_ref,original_charge_ref,amount_paise,outcome)
                VALUES ('REFUND',?,gen_random_uuid()::text,?,?,'SUCCEEDED')
                ON CONFLICT (kind,operation_ref) DO UPDATE SET outcome='SUCCEEDED'
                WHERE ? AND simulator_operations.outcome='FAILED'
                AND simulator_operations.original_charge_ref=excluded.original_charge_ref
                AND simulator_operations.amount_paise=excluded.amount_paise
                """).params(ref,charge,amount,retry).update();
        return lookup("REFUND",ref,amount);
    }

    private Result lookup(String kind, UUID ref, long amount) {
        return db.sql("""
                SELECT provider_ref,outcome FROM simulator_operations
                WHERE kind=? AND operation_ref=? AND amount_paise=?
                """).params(kind,ref,amount).query((r,i) -> new Result(r.getString(1),r.getString(2))).single();
    }
}
