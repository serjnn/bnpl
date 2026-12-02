package com.bnpl.ledger.repository;

import com.bnpl.ledger.domain.LedgerLineEntity;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface LedgerLineRepository extends JpaRepository<LedgerLineEntity, UUID> {

    interface OrderClearingSumProjection {
        UUID getOrderId();
        BigDecimal getNetAmount();
    }

    @Query("SELECT COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) " +
           "FROM LedgerLineEntity l " +
           "JOIN l.journalEntry je " +
           "JOIN l.account a " +
           "WHERE je.referenceId = :referenceId AND a.code = :accountCode")
    BigDecimal sumNetBalanceByReferenceIdAndAccountCode(@Param("referenceId") UUID referenceId,
                                                        @Param("accountCode") String accountCode);

    @Query("SELECT je.referenceId AS orderId, " +
           "COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) AS netAmount " +
           "FROM LedgerLineEntity l " +
           "JOIN l.journalEntry je " +
           "JOIN l.account a " +
           "WHERE je.referenceId IN :orderIds AND a.code = :accountCode AND je.createdAt <= :asOf " +
           "GROUP BY je.referenceId")
    List<OrderClearingSumProjection> sumNetBalancesByReferenceIdsAndAccountCodeAsOf(
            @Param("orderIds") List<UUID> orderIds,
            @Param("accountCode") String accountCode,
            @Param("asOf") Instant asOf);

    @Query("SELECT je.referenceId AS orderId, " +
           "COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) AS netAmount " +
           "FROM LedgerLineEntity l " +
           "JOIN l.journalEntry je " +
           "JOIN l.account a " +
           "WHERE a.code = :accountCode AND je.createdAt <= :asOf " +
           "GROUP BY je.referenceId " +
           "HAVING COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) <> 0 " +
           "ORDER BY je.referenceId ASC")
    List<OrderClearingSumProjection> findFirstClearingOrderSumsAsOf(
            @Param("accountCode") String accountCode,
            @Param("asOf") Instant asOf,
            Pageable pageable);

    @Query("SELECT je.referenceId AS orderId, " +
           "COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) AS netAmount " +
           "FROM LedgerLineEntity l " +
           "JOIN l.journalEntry je " +
           "JOIN l.account a " +
           "WHERE a.code = :accountCode AND je.createdAt <= :asOf AND je.referenceId > :lastOrderId " +
           "GROUP BY je.referenceId " +
           "HAVING COALESCE(SUM(CASE WHEN l.direction = com.bnpl.ledger.domain.LineDirection.DEBIT THEN l.amount ELSE -l.amount END), 0.00) <> 0 " +
           "ORDER BY je.referenceId ASC")
    List<OrderClearingSumProjection> findNextClearingOrderSumsAsOf(
            @Param("accountCode") String accountCode,
            @Param("asOf") Instant asOf,
            @Param("lastOrderId") UUID lastOrderId,
            Pageable pageable);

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
