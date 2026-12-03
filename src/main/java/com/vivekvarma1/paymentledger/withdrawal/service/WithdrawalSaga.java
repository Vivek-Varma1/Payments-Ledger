package com.vivekvarma1.paymentledger.withdrawal.service;

import com.vivekvarma1.paymentledger.withdrawal.payout.PayoutOutcome;
import com.vivekvarma1.paymentledger.withdrawal.payout.SimulatedPayoutProvider;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class WithdrawalSaga {

    private final WithdrawalSagaState state;
    private final SimulatedPayoutProvider payoutProvider;

    public WithdrawalSaga(
            WithdrawalSagaState state,
            SimulatedPayoutProvider payoutProvider
    ) {
        this.state = state;
        this.payoutProvider = payoutProvider;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void process(
            UUID withdrawalId,
            PayoutOutcome simulatedOutcome
    ) {

        var pending = state.loadPending(withdrawalId);

        // Already finalized or unavailable.
        if (pending.isEmpty()) {
            return;
        }

        var withdrawal = pending.get();

        // Independent provider operation.
        var result = payoutProvider.submitOrGet(
                withdrawal.id(),
                withdrawal.amountPaise(),
                simulatedOutcome
        );

        // Unknown or unresolved payout must not be compensated.
        if (result.outcome() == PayoutOutcome.PENDING) {
            return;
        }

        // Finalize using a separate local DB transaction.
        state.finish(result);
    }
}