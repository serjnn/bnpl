package com.bnpl.schedule.repository;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class ScheduleOptimisticLockingIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=schedule_schema");
        registry.add("spring.datasource.username", () -> "schedule_app");
        registry.add("spring.datasource.password", () -> "ScheduleAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "schedule_schema");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "schedule_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "schedule_schema");
        registry.add("spring.liquibase.user", () -> "schedule_migrator");
        registry.add("spring.liquibase.password", () -> "ScheduleMigratorPass2026!");
    }

    @Autowired
    private PaymentScheduleRepository scheduleRepository;

    @Autowired
    private InstallmentRepository installmentRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void shouldFindDueInstallmentsViaCompositeDueDateIdCursorWithoutNPlusOneOrPreSelectOnInsert() {
        Statistics stats = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        stats.clear();

        UUID orderId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, UUID.randomUUID(), new BigDecimal("100.00"),
                new BigDecimal("75.00"), "tok_card_123", ScheduleStatus.ACTIVE, Instant.parse("2026-12-01T10:00:00Z")
        );

        InstallmentEntity inst1 = new InstallmentEntity(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                1, new BigDecimal("25.00"), LocalDate.of(2026, 11, 30), InstallmentStatus.PENDING
        );
        InstallmentEntity inst2 = new InstallmentEntity(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                2, new BigDecimal("25.00"), LocalDate.of(2026, 12, 1), InstallmentStatus.PENDING
        );

        schedule.addInstallment(inst1);
        schedule.addInstallment(inst2);

        scheduleRepository.saveAndFlush(schedule);

        // Zero extra SELECTs before INSERT thanks to Persistable<UUID>
        assertThat(stats.getEntityInsertCount()).isEqualTo(3);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);

        entityManager.clear();
        stats.clear();

        List<InstallmentEntity> page1 = installmentRepository.findFirstDueInstallments(
                LocalDate.of(2026, 12, 1), PageRequest.of(0, 1));
        assertThat(page1).hasSize(1);
        assertThat(page1.get(0).getId()).isEqualTo(inst1.getId());
        assertThat(page1.get(0).getSchedule().getOrderId()).isEqualTo(orderId);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);

        List<InstallmentEntity> page2 = installmentRepository.findNextDueInstallments(
                LocalDate.of(2026, 12, 1),
                page1.get(0).getDueDate(),
                page1.get(0).getId(),
                PageRequest.of(0, 1)
        );
        assertThat(page2).hasSize(1);
        assertThat(page2.get(0).getId()).isEqualTo(inst2.getId());
    }

    @Test
    void shouldThrowOptimisticLockExceptionOnConcurrentUpdate() {
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100.00"),
                new BigDecimal("75.00"), "tok_card_concurrent", ScheduleStatus.ACTIVE, Instant.parse("2026-12-01T10:00:00Z")
        );
        InstallmentEntity inst = new InstallmentEntity(
                UUID.randomUUID(), 2, new BigDecimal("25.00"), LocalDate.of(2026, 12, 1), InstallmentStatus.PENDING
        );
        schedule.addInstallment(inst);

        scheduleRepository.saveAndFlush(schedule);
        entityManager.clear();

        InstallmentEntity loadedEntity = installmentRepository.findById(inst.getId()).orElseThrow();

        entityManager.createNativeQuery("UPDATE schedule_schema.installments SET version = version + 1 WHERE id = :id")
                .setParameter("id", inst.getId())
                .executeUpdate();

        loadedEntity.markProcessing(Instant.parse("2026-12-01T10:05:00Z"));
        assertThatThrownBy(() -> {
            installmentRepository.saveAndFlush(loadedEntity);
            entityManager.flush();
        }).isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }
}
