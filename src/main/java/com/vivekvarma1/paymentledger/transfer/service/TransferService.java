package com.vivekvarma1.paymentledger.transfer.service;

import com.vivekvarma1.paymentledger.account.entity.Account;
import com.vivekvarma1.paymentledger.account.entity.AccountType;
import com.vivekvarma1.paymentledger.account.repository.AccountRepository;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerTransactionRepository;
import com.vivekvarma1.paymentledger.ledger.service.PostingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class TransferService {

    private final AccountRepository accountRepository;
    private final LedgerTransactionRepository transactionRepository;
    private final PostingService postingService;
    private final JdbcTemplate jdbcTemplate;

    public TransferService(
            AccountRepository accountRepository,
            LedgerTransactionRepository transactionRepository,
            PostingService postingService,
            JdbcTemplate jdbcTemplate
    ) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.postingService = postingService;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LedgerTransaction transfer(
            UUID userId,
            String idempotencyKey,
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountPaise
    ) {
        if (userId == null || sourceAccountId == null || destinationAccountId == null) {
            throw new IllegalArgumentException("User and account IDs are required");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("Idempotency key must contain 1 to 128 characters");
        }

        Account source = accountRepository.findById(sourceAccountId)
                .orElseThrow(() -> new IllegalArgumentException("Source wallet is unavailable"));
        if (source.getType() != AccountType.WALLET || !userId.equals(source.getUserId())) {
            throw new IllegalArgumentException("Source wallet is unavailable");
        }

        int claimed = jdbcTemplate.update("""
                INSERT INTO transfer_idempotency (user_id, idempotency_key)
                VALUES (?, ?)
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                """, userId, idempotencyKey);

        if (claimed == 0) {
            UUID originalId = jdbcTemplate.queryForObject("""
                    SELECT ledger_transaction_id
                    FROM transfer_idempotency
                    WHERE user_id = ? AND idempotency_key = ?
                    """, UUID.class, userId, idempotencyKey);

            if (originalId == null) {
                throw new IllegalStateException("Idempotency record has no posted transaction");
            }

            LedgerTransaction original = transactionRepository.findById(originalId)
                    .orElseThrow(() -> new IllegalStateException("Posted transaction is missing"));

            if (!original.getSourceAccountId().equals(sourceAccountId)
                    || !original.getDestinationAccountId().equals(destinationAccountId)
                    || original.getAmountPaise() != amountPaise) {
                throw new IdempotencyConflictException();
            }

            return original;
        }

        LedgerTransaction posted = postingService.postTransfer(
                sourceAccountId, destinationAccountId, amountPaise);

        jdbcTemplate.update("""
                UPDATE transfer_idempotency
                SET ledger_transaction_id = ?
                WHERE user_id = ? AND idempotency_key = ?
                """, posted.getId(), userId, idempotencyKey);

        return posted;
    }

    public static final class IdempotencyConflictException extends RuntimeException {

        public IdempotencyConflictException() {
            super("Idempotency key was already used for a different transfer");
        }
    }
}