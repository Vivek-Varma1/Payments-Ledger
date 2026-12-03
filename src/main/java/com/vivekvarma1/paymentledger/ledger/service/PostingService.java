package com.vivekvarma1.paymentledger.ledger.service;

import com.vivekvarma1.paymentledger.account.entity.Account;
import com.vivekvarma1.paymentledger.account.entity.AccountStatus;
import com.vivekvarma1.paymentledger.account.entity.AccountType;
import com.vivekvarma1.paymentledger.account.entity.Currency;
import com.vivekvarma1.paymentledger.account.repository.AccountRepository;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerEntry;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransactionType;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerTransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Service
public class PostingService {

    private static final UUID FUNDING_ACCOUNT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final AccountRepository accountRepository;
    private final LedgerTransactionRepository transactionRepository;
    private final LedgerEntryRepository entryRepository;

    public PostingService(
            AccountRepository accountRepository,
            LedgerTransactionRepository transactionRepository,
            LedgerEntryRepository entryRepository
    ) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.entryRepository = entryRepository;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LedgerTransaction postTransfer(
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountPaise
    ) {
        requireValidMovement(sourceAccountId, destinationAccountId, amountPaise);
        LockedAccounts accounts = lockAccounts(sourceAccountId, destinationAccountId);

        requireActiveWallet(accounts.source());
        requireActiveWallet(accounts.destination());

        if (accounts.source().getCurrency() != accounts.destination().getCurrency()) {
            throw new IllegalArgumentException("Wallet currencies must match");
        }

        BigDecimal sourceBalance = entryRepository.getBalancePaise(sourceAccountId);
        if (sourceBalance.compareTo(BigDecimal.valueOf(amountPaise)) < 0) {
            throw new IllegalStateException("Insufficient funds");
        }

        return post(
                LedgerTransactionType.TRANSFER,
                sourceAccountId,
                destinationAccountId,
                amountPaise
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerTransaction postDeposit(UUID walletId, long amountPaise) {
        requireValidMovement(FUNDING_ACCOUNT_ID, walletId, amountPaise);
        LockedAccounts accounts = lockAccounts(FUNDING_ACCOUNT_ID, walletId);

        if (accounts.source().getType() != AccountType.FUNDING
                || accounts.source().getCurrency() != Currency.INR
                || accounts.destination().getType() != AccountType.WALLET
                || accounts.destination().getCurrency() != Currency.INR) {
            throw new IllegalStateException("Deposit requires an INR funding account and wallet");
        }

        return post(LedgerTransactionType.DEPOSIT, FUNDING_ACCOUNT_ID, walletId, amountPaise);
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerTransaction postWithdrawal(
            UUID userId,
            UUID walletId,
            long amountPaise
    ) {
        if (userId == null || walletId == null) {
            throw new IllegalArgumentException(
                    "User ID and wallet ID are required"
            );
        }

        if (amountPaise <= 0) {
            throw new IllegalArgumentException(
                    "Withdrawal amount must be positive"
            );
        }

        UUID fundingId = UUID.fromString(
                "00000000-0000-0000-0000-000000000001"
        );

        if (walletId.equals(fundingId)) {
            throw new IllegalArgumentException("Invalid wallet");
        }

        // Always acquire both locks in UUID order.
        boolean walletFirst = walletId.compareTo(fundingId) < 0;

        Account first = lockAccount(
                walletFirst ? walletId : fundingId
        );

        Account second = lockAccount(
                walletFirst ? fundingId : walletId
        );

        Account wallet = walletFirst ? first : second;
        Account funding = walletFirst ? second : first;

        // Verify ownership.
        if (wallet.getType() != AccountType.WALLET
                || !userId.equals(wallet.getUserId())) {
            throw new IllegalArgumentException(
                    "Wallet is unavailable"
            );
        }

        if (wallet.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalStateException(
                    "Wallet must be active"
            );
        }

        if (funding.getType() != AccountType.FUNDING
                || funding.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalStateException(
                    "Funding account is unavailable"
            );
        }

        if (wallet.getCurrency() != funding.getCurrency()) {
            throw new IllegalArgumentException(
                    "Currency mismatch"
            );
        }

        // Check available funds only after acquiring both locks.
        BigDecimal balance =
                entryRepository.getBalancePaise(walletId);

        if (balance.compareTo(BigDecimal.valueOf(amountPaise)) < 0) {
            throw new IllegalStateException("Insufficient funds");
        }

        LedgerTransaction transaction =
                transactionRepository.saveAndFlush(
                        new LedgerTransaction(
                                LedgerTransactionType.WITHDRAWAL,
                                walletId,
                                fundingId,
                                amountPaise
                        )
                );

        entryRepository.saveAll(List.of(
                new LedgerEntry(
                        transaction.getId(),
                        walletId,
                        -amountPaise
                ),
                new LedgerEntry(
                        transaction.getId(),
                        fundingId,
                        amountPaise
                )
        ));

        return transaction;
    }
    @Transactional(propagation = Propagation.MANDATORY)
    LedgerTransaction postTransferReversal(
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountPaise
    ) {
        if (sourceAccountId == null || destinationAccountId == null) {
            throw new IllegalArgumentException("Account IDs are required");
        }

        if (sourceAccountId.equals(destinationAccountId)) {
            throw new IllegalArgumentException("Accounts must be different");
        }

        if (amountPaise <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        // Acquire account locks in the same order as normal transfers.
        boolean sourceFirst =
                sourceAccountId.compareTo(destinationAccountId) < 0;

        Account first = lockAccount(
                sourceFirst ? sourceAccountId : destinationAccountId
        );

        Account second = lockAccount(
                sourceFirst ? destinationAccountId : sourceAccountId
        );

        Account source = sourceFirst ? first : second;
        Account destination = sourceFirst ? second : first;

        if (source.getType() != AccountType.WALLET
                || destination.getType() != AccountType.WALLET) {
            throw new IllegalArgumentException(
                    "Transfer reversal requires two wallets"
            );
        }

        if (source.getStatus() != AccountStatus.ACTIVE
                || destination.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Both wallets must be active");
        }

        if (source.getCurrency() != destination.getCurrency()) {
            throw new IllegalArgumentException("Currency mismatch");
        }

        BigDecimal balance =
                entryRepository.getBalancePaise(sourceAccountId);

        if (balance.compareTo(BigDecimal.valueOf(amountPaise)) < 0) {
            throw new IllegalStateException(
                    "Insufficient funds for reversal"
            );
        }

        LedgerTransaction reversal =
                transactionRepository.saveAndFlush(
                        new LedgerTransaction(
                                LedgerTransactionType.REVERSAL,
                                sourceAccountId,
                                destinationAccountId,
                                amountPaise
                        )
                );

        entryRepository.saveAll(List.of(
                new LedgerEntry(
                        reversal.getId(),
                        sourceAccountId,
                        -amountPaise
                ),
                new LedgerEntry(
                        reversal.getId(),
                        destinationAccountId,
                        amountPaise
                )
        ));

        return reversal;
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerTransaction postWithdrawalCompensation(
            UUID walletId,
            long amountPaise
    ) {

        if (walletId == null || amountPaise <= 0) {
            throw new IllegalArgumentException(
                    "Invalid compensation request"
            );
        }

        UUID fundingId = UUID.fromString(
                "00000000-0000-0000-0000-000000000001"
        );

        if (walletId.equals(fundingId)) {
            throw new IllegalArgumentException("Invalid wallet");
        }

        boolean walletFirst =
                walletId.compareTo(fundingId) < 0;

        Account first = lockAccount(
                walletFirst ? walletId : fundingId
        );

        Account second = lockAccount(
                walletFirst ? fundingId : walletId
        );

        Account wallet = walletFirst ? first : second;
        Account funding = walletFirst ? second : first;

        if (wallet.getType() != AccountType.WALLET
                || funding.getType() != AccountType.FUNDING) {

            throw new IllegalArgumentException(
                    "Invalid compensation accounts"
            );
        }

        if (wallet.getCurrency() != funding.getCurrency()) {
            throw new IllegalArgumentException(
                    "Currency mismatch"
            );
        }

        LedgerTransaction compensation =
                transactionRepository.saveAndFlush(
                        new LedgerTransaction(
                                LedgerTransactionType.REVERSAL,
                                fundingId,
                                walletId,
                                amountPaise
                        )
                );

        entryRepository.saveAll(List.of(
                new LedgerEntry(
                        compensation.getId(),
                        fundingId,
                        -amountPaise
                ),
                new LedgerEntry(
                        compensation.getId(),
                        walletId,
                        amountPaise
                )
        ));

        return compensation;
    }
    private LedgerTransaction post(
            LedgerTransactionType type,
            UUID sourceId,
            UUID destinationId,
            long amountPaise
    ) {
        LedgerTransaction transaction = transactionRepository.saveAndFlush(
                new LedgerTransaction(type, sourceId, destinationId, amountPaise));

        UUID transactionId = transaction.getId();
        entryRepository.saveAll(List.of(
                new LedgerEntry(transactionId, sourceId, -amountPaise),
                new LedgerEntry(transactionId, destinationId, amountPaise)
        ));

        return transaction;
    }

    private LockedAccounts lockAccounts(UUID sourceId, UUID destinationId) {
        boolean sourceFirst = sourceId.compareTo(destinationId) < 0;
        Account first = lockAccount(sourceFirst ? sourceId : destinationId);
        Account second = lockAccount(sourceFirst ? destinationId : sourceId);

        return sourceFirst
                ? new LockedAccounts(first, second)
                : new LockedAccounts(second, first);
    }

    private Account lockAccount(UUID id) {
        return accountRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + id));
    }

    private void requireValidMovement(UUID sourceId, UUID destinationId, long amountPaise) {
        if (sourceId == null || destinationId == null) {
            throw new IllegalArgumentException("Both account IDs are required");
        }
        if (sourceId.equals(destinationId)) {
            throw new IllegalArgumentException("Source and destination must differ");
        }
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }
    }

    private void requireActiveWallet(Account account) {
        if (account.getType() != AccountType.WALLET) {
            throw new IllegalArgumentException("Transfers require wallet accounts");
        }
        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Wallet must be active");
        }
    }

    private record LockedAccounts(Account source, Account destination) {
    }
}