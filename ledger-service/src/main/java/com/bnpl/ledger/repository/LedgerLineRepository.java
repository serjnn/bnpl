package com.bnpl.ledger.repository;

import com.bnpl.ledger.domain.LedgerLineEntity;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Repository
public interface LedgerLineRepository extends JpaRepository<LedgerLineEntity, UUID> {

    @Query("SELECT COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) " +
           "FROM LedgerLineEntity l " +
           "JOIN l.journalEntry je " +
           "JOIN l.account a " +
           "WHERE je.referenceId = :referenceId AND a.code = :accountCode")
    BigDecimal sumNetBalanceByReferenceIdAndAccountCode(@Param("referenceId") UUID referenceId,
                                                        @Param("accountCode") String accountCode);

    @Query("SELECT new com.bnpl.ledger.dto.AccountBalanceResponse(" +
           "a.code, a.type, " +
           "COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE 0.00 END), 0.00), " +
           "COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.CREDIT THEN l.amount ELSE 0.00 END), 0.00)) " +
           "FROM LedgerAccountEntity a " +
           "LEFT JOIN LedgerLineEntity l ON l.account = a " +
           "GROUP BY a.id, a.code, a.type " +
           "ORDER BY a.code ASC")
    List<AccountBalanceResponse> findAccountBalances();
}
