package com.vivekvarma1.paymentledger.user.service;

import com.vivekvarma1.paymentledger.account.entity.Account;
import com.vivekvarma1.paymentledger.account.entity.Currency;
import com.vivekvarma1.paymentledger.account.repository.AccountRepository;
import com.vivekvarma1.paymentledger.user.entity.User;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class UserWalletService {

    private final JdbcTemplate jdbcTemplate;
    private final AccountRepository accountRepository;

    public UserWalletService(
            JdbcTemplate jdbcTemplate,
            AccountRepository accountRepository
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.accountRepository = accountRepository;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UserWallet findOrCreateForVerifiedEmail(String verifiedEmail) {
        User candidate = new User(verifiedEmail);
        UUID candidateId = UUID.randomUUID();

        int inserted = jdbcTemplate.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, ?)
                ON CONFLICT (email) DO NOTHING
                """,
                candidateId,
                candidate.getEmail(),
                candidate.getCreatedAt().atOffset(ZoneOffset.UTC));

        if (inserted == 1) {
            Account wallet = accountRepository.save(
                    Account.wallet(candidateId, Currency.INR));
            return new UserWallet(candidateId, wallet.getId());
        }

        return jdbcTemplate.query("""
                SELECT u.id AS user_id, a.id AS wallet_id
                FROM app_users u
                JOIN accounts a ON a.user_id = u.id
                WHERE u.email = ?
                  AND a.account_type = 'WALLET'
                  AND a.currency = 'INR'
                """,
                (rs, rowNumber) -> new UserWallet(
                        rs.getObject("user_id", UUID.class),
                        rs.getObject("wallet_id", UUID.class)),
                candidate.getEmail())
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Existing user has no INR wallet"));
    }

    public record UserWallet(UUID userId, UUID walletId) {
    }
}