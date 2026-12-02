package com.bnpl.ledger.repository;

import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.config.LedgerWebConfig;
import com.bnpl.ledger.domain.DuplicateReversalException;
import com.bnpl.ledger.domain.EntryStatus;
import com.bnpl.ledger.domain.ImmutableLedgerException;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import com.bnpl.ledger.dto.JournalEntryResponse;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.bnpl.ledger.service.ReconciliationTransactionService;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import({DoubleEntryLedgerService.class, ReconciliationTransactionService.class, LedgerWebConfig.class})
@EnableConfigurationProperties(LedgerProperties.class)
class LedgerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=ledger_schema");
        registry.add("spring.datasource.username", () -> "ledger_app");
        registry.add("spring.datasource.password", () -> "LedgerAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "ledger_schema");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.change-log", () -> "classpath:db/changelog/db.changelog-master.yaml");
        registry.add("spring.liquibase.default-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.user", () -> "ledger_migrator");
        registry.add("spring.liquibase.password", () -> "LedgerMigratorPass2026!");
        registry.add("bnpl.ledger.mdr-rate", () -> "0.04");
        registry.add("bnpl.ledger.payment-service-url", () -> "http://localhost:8082");
        registry.add("bnpl.ledger.reconciliation-cron", () -> "0 30 2 * * ?");
        registry.add("bnpl.ledger.reconciliation-batch-size", () -> "50");
        registry.add("bnpl.ledger.timeout-ms", () -> "5000");
    }

    @Autowired
    private DoubleEntryLedgerService ledgerService;

    @Autowired
    private ReconciliationTransactionService reconciliationTransactionService;

    @Autowired
    private ReconciliationQuarantineRepository quarantineRepository;

    @Autowired
    private LedgerLineRepository ledgerLineRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void shouldPersistBalancedEntriesIdempotentlyAndQueryWithoutNPlusOne() {
        UUID orderId = UUID.randomUUID();
        UUID authEventId = UUID.randomUUID();
        UUID settleEventId = UUID.randomUUID();

        OrderAuthorizedEvent authEvent = new OrderAuthorizedEvent(
                authEventId, orderId, UUID.randomUUID(), "ORDER-TC-01", new BigDecimal("100.00"), "RUB", "tok_abc", Instant.now()
        );
        PaymentSettledEvent settledEvent = new PaymentSettledEvent(
                settleEventId, UUID.randomUUID(), orderId, UUID.randomUUID(), null, 1,
                new BigDecimal("25.00"), "RUB", "tx_bank_1", Instant.now()
        );

        ledgerService.recordOrderAuthorized(authEventId, authEvent);
        // Replay same eventId -> idempotent no-op
        JournalEntryEntity duplicateAuth = ledgerService.recordOrderAuthorized(authEventId, authEvent);
        assertThat(duplicateAuth).isNull();

        ledgerService.recordPaymentSettled(settleEventId, settledEvent);
        entityManager.flush();
        entityManager.clear();

        Statistics stats = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        stats.clear();

        List<JournalEntryResponse> entries = ledgerService.getEntriesByReferenceId(orderId);
        long queryCount = stats.getPrepareStatementCount();

        assertThat(entries).hasSize(2);
        // Single JOIN FETCH query loads entries + lines + accounts without N+1
        assertThat(queryCount).isEqualTo(1);

        List<AccountBalanceResponse> balances = ledgerService.getAccountBalances();
        assertThat(balances).hasSize(4);

        BigDecimal totalDebits = balances.stream().map(AccountBalanceResponse::totalDebit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal totalCredits = balances.stream().map(AccountBalanceResponse::totalCredit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(totalDebits).isEqualByComparingTo("125.00");
        assertThat(totalCredits).isEqualByComparingTo("125.00");

        // Reconcile matching settlement -> not quarantined
        assertThat(reconciliationTransactionService.reconcileOrder(orderId, new BigDecimal("25.00"))).isFalse();

        // Reconcile 1-kopek drift -> quarantined
        assertThat(reconciliationTransactionService.reconcileOrder(orderId, new BigDecimal("25.01"))).isTrue();
        List<ReconciliationQuarantineEntity> openQuarantines =
                quarantineRepository.findByStatusOrderByCreatedAtDesc(QuarantineStatus.OPEN);
        assertThat(openQuarantines).hasSize(1);
        assertThat(openQuarantines.get(0).getOrderId()).isEqualTo(orderId);

        // Verify keyset cursor pagination across journal entries loads lines via JOIN FETCH
        List<JournalEntryEntity> firstPage = reconciliationTransactionService.loadJournalEntryAuditBatch(null, 1);
        assertThat(firstPage).hasSize(1);
        List<JournalEntryEntity> secondPage = reconciliationTransactionService.loadJournalEntryAuditBatch(firstPage.get(0).getId(), 10);
        assertThat(secondPage).hasSize(1);
        assertThat(secondPage.get(0).getId()).isNotEqualTo(firstPage.get(0).getId());
    }

    @Test
    void shouldRejectAppendOnlyMutationViaPreUpdateAndReverseViaNewEntry() {
        UUID orderId = UUID.randomUUID();
        OrderAuthorizedEvent authEvent = new OrderAuthorizedEvent(
                UUID.randomUUID(), orderId, UUID.randomUUID(), "ORDER-TC-02", new BigDecimal("50.00"), "RUB", "tok_xyz", Instant.now()
        );

        JournalEntryEntity posted = ledgerService.recordOrderAuthorized(UUID.randomUUID(), authEvent);
        entityManager.flush();

        // Reversing creates a NEW REVERSED journal entry while keeping original POSTED
        JournalEntryEntity reversal = ledgerService.reverseJournalEntry(posted.getId());
        entityManager.flush();

        // Attempting a second reversal on the same original entry must fail with DuplicateReversalException
        assertThatThrownBy(() -> ledgerService.reverseJournalEntry(posted.getId()))
                .isInstanceOf(DuplicateReversalException.class);
        entityManager.clear();

        List<JournalEntryResponse> entries = ledgerService.getEntriesByReferenceId(orderId);
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).status()).isEqualTo(EntryStatus.POSTED);
        assertThat(entries.get(1).status()).isEqualTo(EntryStatus.REVERSED);

        // Net balance on ASSET_RECEIVABLES after reversal must be 0.00
        BigDecimal netReceivables = ledgerLineRepository.sumNetBalanceByReferenceIdAndAccountCode(
                orderId, LedgerAccountCodes.ASSET_RECEIVABLES);
        assertThat(netReceivables).isEqualByComparingTo("0.00");

        JournalEntryEntity reloaded = entityManager.find(JournalEntryEntity.class, posted.getId());
        assertThatThrownBy(reloaded::preventUpdate).isInstanceOf(ImmutableLedgerException.class);
        assertThatThrownBy(reloaded::preventDelete).isInstanceOf(ImmutableLedgerException.class);
        assertThat(reloaded.getLines())
                .extracting(line -> line.getAccount().getCode())
                .containsExactlyInAnyOrder(
                        LedgerAccountCodes.ASSET_RECEIVABLES,
                        LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE,
                        LedgerAccountCodes.REVENUE_MDR_FEE
                );
    }
}
