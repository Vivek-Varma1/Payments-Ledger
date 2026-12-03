package com.vivekvarma1.paymentledger.withdrawal.payout;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class SimulatedPayoutProvider {

    private final JdbcTemplate jdbc;

    public SimulatedPayoutProvider(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(
            propagation = Propagation.REQUIRES_NEW,
            isolation = Isolation.READ_COMMITTED
    )
    public PayoutResult submitOrGet(
            UUID withdrawalId,
            long amountPaise,
            PayoutOutcome simulatedOutcome
    ) {

        if (withdrawalId == null
                || amountPaise <= 0
                || simulatedOutcome == null) {
            throw new IllegalArgumentException(
                    "Invalid payout request"
            );
        }

        String reference = "sim-" + withdrawalId;

        jdbc.update("""
                INSERT INTO simulated_payouts (
                    withdrawal_id,
                    amount_paise,
                    payout_reference,
                    outcome
                )
                VALUES (?, ?, ?, ?)
                ON CONFLICT (withdrawal_id) DO NOTHING
                """,
                withdrawalId,
                amountPaise,
                reference,
                simulatedOutcome.name()
        );

        PayoutResult result = jdbc.queryForObject("""
                SELECT withdrawal_id,
                       amount_paise,
                       payout_reference,
                       outcome
                FROM simulated_payouts
                WHERE withdrawal_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new PayoutResult(
                        rs.getObject("withdrawal_id", UUID.class),
                        rs.getLong("amount_paise"),
                        rs.getString("payout_reference"),
                        PayoutOutcome.valueOf(
                                rs.getString("outcome")
                        )
                ),
                withdrawalId
        );

        if (result.amountPaise() != amountPaise) {
            throw new IllegalArgumentException(
                    "Payout amount differs from original request"
            );
        }

        // Allow an unresolved simulated payout to settle later.
        if (result.outcome() == PayoutOutcome.PENDING
                && simulatedOutcome != PayoutOutcome.PENDING) {

            jdbc.update("""
                    UPDATE simulated_payouts
                    SET outcome = ?,
                        updated_at = CURRENT_TIMESTAMP
                    WHERE withdrawal_id = ?
                    AND outcome = 'PENDING'
                    """,
                    simulatedOutcome.name(),
                    withdrawalId
            );

            return new PayoutResult(
                    withdrawalId,
                    amountPaise,
                    result.reference(),
                    simulatedOutcome
            );
        }

        // Existing terminal results are never changed.
        return result;
    }

    public record PayoutResult(
            UUID withdrawalId,
            long amountPaise,
            String reference,
            PayoutOutcome outcome
    ) {
    }
}