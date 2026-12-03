package com.vivekvarma1.paymentledger.withdrawal.service;

import com.vivekvarma1.paymentledger.withdrawal.payout.PayoutOutcome;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(
        name = "app.withdrawal.saga.enabled",
        havingValue = "true"
)
public class WithdrawalSagaWorker {

    private static final Logger log =
            LoggerFactory.getLogger(WithdrawalSagaWorker.class);

    private static final int MAX_BATCH_SIZE = 10;

    private final WithdrawalSagaState state;
    private final WithdrawalSaga saga;
    private final PayoutOutcome simulatedOutcome;

    public WithdrawalSagaWorker(
            WithdrawalSagaState state,
            WithdrawalSaga saga,
            @Value("${app.withdrawal.simulated-outcome:SUCCEEDED}")
            PayoutOutcome simulatedOutcome
    ) {
        this.state = state;
        this.saga = saga;
        this.simulatedOutcome = simulatedOutcome;
    }

    @Scheduled(
            fixedDelayString =
                    "${app.withdrawal.poll-delay-ms:2000}"
    )
    public void processPendingWithdrawals() {

        for (int i = 0; i < MAX_BATCH_SIZE; i++) {

            var claimed = state.claimNext();

            if (claimed.isEmpty()) {
                return;
            }

            UUID withdrawalId = claimed.get();

            try {
                saga.process(
                        withdrawalId,
                        simulatedOutcome
                );
            } catch (RuntimeException exception) {

                // Leave the withdrawal pending.
                // The processing lease allows retry after expiry.
                log.error(
                        "Withdrawal processing will be retried: {}",
                        withdrawalId,
                        exception
                );
            }
        }
    }
}