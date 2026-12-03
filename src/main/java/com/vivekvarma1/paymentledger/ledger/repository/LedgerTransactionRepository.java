package com.vivekvarma1.paymentledger.ledger.repository;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerTransaction;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface LedgerTransactionRepository
        extends JpaRepository<LedgerTransaction, UUID> {
}