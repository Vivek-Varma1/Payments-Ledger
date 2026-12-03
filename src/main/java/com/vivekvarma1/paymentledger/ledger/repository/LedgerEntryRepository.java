package com.vivekvarma1.paymentledger.ledger.repository;

import com.vivekvarma1.paymentledger.ledger.entity.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    @Query(value = """
            SELECT COALESCE(SUM(signed_amount_paise), 0)
            FROM ledger_entries
            WHERE account_id = :accountId
            """, nativeQuery = true)
    BigDecimal getBalancePaise(@Param("accountId") UUID accountId);
}